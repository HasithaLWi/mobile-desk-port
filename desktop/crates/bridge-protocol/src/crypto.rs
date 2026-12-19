use aes_gcm::{
    aead::{Aead, KeyInit, Payload},
    Aes256Gcm,
};
use hkdf::Hkdf;
use p256::{
    ecdh::EphemeralSecret,
    ecdsa::{signature::Signer, signature::Verifier, Signature, SigningKey, VerifyingKey},
    pkcs8::{DecodePublicKey, EncodePublicKey},
    PublicKey,
};
use rand::rngs::OsRng;
use sha2::{Digest, Sha256};
use thiserror::Error;

const HKDF_INFO_UDP_KEY: &[u8] = b"deskbridge-v1-udp-aes256gcm";
const HKDF_INFO_SAS: &[u8] = b"deskbridge-v1-sas-6digit";

#[derive(Debug, Error)]
pub enum CryptoError {
    #[error("invalid public key encoding")]
    InvalidPublicKey,
    #[error("signature verification failed")]
    InvalidSignature,
    #[error("aead encryption/decryption failed")]
    AeadFailed,
    #[error("replay or stale packet sequence: {seq} (last {last_seq})")]
    ReplayDetected { seq: u64, last_seq: u64 },
    #[error("datagram too short")]
    DatagramTooShort,
}

/// Persistent device identity using P-256 ECDSA (matches Android Keystore TEE/StrongBox).
pub struct DeviceIdentity {
    signing_key: SigningKey,
}

impl DeviceIdentity {
    pub fn generate() -> Self {
        Self {
            signing_key: SigningKey::random(&mut OsRng),
        }
    }

    pub fn verifying_key(&self) -> VerifyingKey {
        *self.signing_key.verifying_key()
    }

    pub fn public_key_spki_der(&self) -> Vec<u8> {
        self.verifying_key()
            .to_public_key_der()
            .expect("SPKI DER encoding")
            .to_vec()
    }

    pub fn sign(&self, msg: &[u8]) -> Vec<u8> {
        let sig: Signature = self.signing_key.sign(msg);
        sig.to_der().as_bytes().to_vec()
    }

    pub fn verify_spki(spki_der: &[u8], msg: &[u8], sig_der: &[u8]) -> Result<(), CryptoError> {
        let vk = VerifyingKey::from_public_key_der(spki_der)
            .map_err(|_| CryptoError::InvalidPublicKey)?;
        let sig = Signature::from_der(sig_der).map_err(|_| CryptoError::InvalidSignature)?;
        vk.verify(msg, &sig)
            .map_err(|_| CryptoError::InvalidSignature)
    }
}

/// Ephemeral P-256 ECDH state used during pairing/session establishment.
pub struct EphemeralExchange {
    secret: EphemeralSecret,
    public_sec1: Vec<u8>,
}

impl EphemeralExchange {
    pub fn new() -> Self {
        let secret = EphemeralSecret::random(&mut OsRng);
        let public_sec1 = PublicKey::from(&secret).to_sec1_bytes().to_vec();
        Self {
            secret,
            public_sec1,
        }
    }

    pub fn public_bytes(&self) -> &[u8] {
        &self.public_sec1
    }

    /// Completes ECDH and derives both a 32-byte AES-256-GCM key and a 6-digit SAS verification string.
    pub fn derive_session(
        self,
        peer_ephemeral_sec1: &[u8],
        salt: &[u8],
    ) -> Result<(UdpCipherSession, String), CryptoError> {
        let peer_pub = PublicKey::from_sec1_bytes(peer_ephemeral_sec1)
            .map_err(|_| CryptoError::InvalidPublicKey)?;
        let shared = self.secret.diffie_hellman(&peer_pub);
        let raw_bytes: &[u8] = shared.raw_secret_bytes().as_ref();
        derive_keys_from_shared(raw_bytes, salt)
    }
}

impl Default for EphemeralExchange {
    fn default() -> Self {
        Self::new()
    }
}

pub fn derive_keys_from_shared(
    shared_secret: &[u8],
    salt: &[u8],
) -> Result<(UdpCipherSession, String), CryptoError> {
    let hk = Hkdf::<Sha256>::new(Some(salt), shared_secret);
    let mut key = [0u8; 32];
    hk.expand(HKDF_INFO_UDP_KEY, &mut key)
        .map_err(|_| CryptoError::AeadFailed)?;

    let mut sas_bytes = [0u8; 4];
    hk.expand(HKDF_INFO_SAS, &mut sas_bytes)
        .map_err(|_| CryptoError::AeadFailed)?;
    let numeric = u32::from_be_bytes(sas_bytes) % 1_000_000;
    let sas = format!("{numeric:06}");

    Ok((UdpCipherSession::new(key), sas))
}

/// AES-256-GCM UDP datagram session with 64-bit monotonic sequence anti-replay protection.
///
/// Wire format: `[8-byte little-endian seq][ciphertext + 16-byte GCM tag]`
/// 12-byte GCM nonce: `[4 zero bytes][8-byte little-endian seq]`
pub struct UdpCipherSession {
    cipher: Aes256Gcm,
    send_seq: u64,
    recv_highest_seq: u64,
    recv_window_mask: u64,
}

impl UdpCipherSession {
    pub fn new(key: [u8; 32]) -> Self {
        let cipher = Aes256Gcm::new_from_slice(&key).expect("32-byte AES-256 key");
        Self {
            cipher,
            send_seq: 0,
            recv_highest_seq: 0,
            recv_window_mask: 0,
        }
    }

    pub fn seal(&mut self, aad: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
        self.send_seq = self.send_seq.checked_add(1).ok_or(CryptoError::AeadFailed)?;
        let seq = self.send_seq;
        let nonce_bytes = seq_to_nonce(seq);
        let nonce = (&nonce_bytes).into();
        let ciphertext = self
            .cipher
            .encrypt(
                nonce,
                Payload {
                    msg: plaintext,
                    aad,
                },
            )
            .map_err(|_| CryptoError::AeadFailed)?;

        let mut out = Vec::with_capacity(8 + ciphertext.len());
        out.extend_from_slice(&seq.to_le_bytes());
        out.extend_from_slice(&ciphertext);
        Ok(out)
    }

    pub fn open(&mut self, aad: &[u8], datagram: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if datagram.len() < 8 + 16 {
            return Err(CryptoError::DatagramTooShort);
        }
        let seq = u64::from_le_bytes(datagram[0..8].try_into().unwrap());
        if seq == 0 {
            return Err(CryptoError::ReplayDetected {
                seq,
                last_seq: self.recv_highest_seq,
            });
        }
        self.check_replay(seq)?;

        let nonce_bytes = seq_to_nonce(seq);
        let nonce = (&nonce_bytes).into();
        let plaintext = self
            .cipher
            .decrypt(
                nonce,
                Payload {
                    msg: &datagram[8..],
                    aad,
                },
            )
            .map_err(|_| CryptoError::AeadFailed)?;

        self.accept_seq(seq);
        Ok(plaintext)
    }

    fn check_replay(&self, seq: u64) -> Result<(), CryptoError> {
        if seq > self.recv_highest_seq {
            return Ok(());
        }
        let delta = self.recv_highest_seq - seq;
        if delta >= 64 {
            return Err(CryptoError::ReplayDetected {
                seq,
                last_seq: self.recv_highest_seq,
            });
        }
        if (self.recv_window_mask & (1u64 << delta)) != 0 {
            return Err(CryptoError::ReplayDetected {
                seq,
                last_seq: self.recv_highest_seq,
            });
        }
        Ok(())
    }

    fn accept_seq(&mut self, seq: u64) {
        if seq > self.recv_highest_seq {
            let shift = seq - self.recv_highest_seq;
            self.recv_window_mask = if shift >= 64 {
                1
            } else {
                (self.recv_window_mask << shift) | 1
            };
            self.recv_highest_seq = seq;
        } else {
            let delta = self.recv_highest_seq - seq;
            self.recv_window_mask |= 1u64 << delta;
        }
    }
}

fn seq_to_nonce(seq: u64) -> [u8; 12] {
    let mut nonce = [0u8; 12];
    nonce[4..12].copy_from_slice(&seq.to_le_bytes());
    nonce
}

pub fn transcript_hash(parts: &[&[u8]]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    for part in parts {
        hasher.update((part.len() as u32).to_le_bytes());
        hasher.update(part);
    }
    hasher.finalize().into()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ecdh_sas_and_aead_replay_protection() {
        let host_id = DeviceIdentity::generate();
        let phone_id = DeviceIdentity::generate();

        let host_eph = EphemeralExchange::new();
        let phone_eph = EphemeralExchange::new();

        let host_pub = host_eph.public_bytes().to_vec();
        let phone_pub = phone_eph.public_bytes().to_vec();
        let salt = b"deskbridge-salt";

        let (mut host_sess, host_sas) = host_eph.derive_session(&phone_pub, salt).unwrap();
        let (mut phone_sess, phone_sas) = phone_eph.derive_session(&host_pub, salt).unwrap();
        assert_eq!(host_sas, phone_sas);
        assert_eq!(host_sas.len(), 6);

        let digest = transcript_hash(&[&host_pub, &phone_pub]);
        let sig = phone_id.sign(&digest);
        DeviceIdentity::verify_spki(&phone_id.public_key_spki_der(), &digest, &sig).unwrap();
        let host_sig = host_id.sign(&digest);
        DeviceIdentity::verify_spki(&host_id.public_key_spki_der(), &digest, &host_sig).unwrap();

        let aad = b"ch:input";
        let sealed = phone_sess.seal(aad, b"dx=10,dy=-5").unwrap();
        let opened = host_sess.open(aad, &sealed).unwrap();
        assert_eq!(opened, b"dx=10,dy=-5");

        // Replay must fail
        let replay = host_sess.open(aad, &sealed);
        assert!(matches!(replay, Err(CryptoError::ReplayDetected { .. })));
    }
}

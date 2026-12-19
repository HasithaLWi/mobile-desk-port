use std::net::SocketAddr;

use serde::{Deserialize, Serialize};

use crate::{ConnectionKind, DiscoveredPeer, MDNS_SERVICE_TYPE};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveryAdvertisement {
    pub service_type: String,
    pub device_id: String,
    pub device_name: String,
    pub control_port: u16,
    pub udp_port: u16,
    pub identity_fingerprint_hex: String,
}

impl DiscoveryAdvertisement {
    pub fn new(
        device_id: impl Into<String>,
        device_name: impl Into<String>,
        control_port: u16,
        udp_port: u16,
        identity_fingerprint_hex: impl Into<String>,
    ) -> Self {
        Self {
            service_type: MDNS_SERVICE_TYPE.to_string(),
            device_id: device_id.into(),
            device_name: device_name.into(),
            control_port,
            udp_port,
            identity_fingerprint_hex: identity_fingerprint_hex.into(),
        }
    }
}

/// Discovery boundary separating mDNS/NSD OS APIs from testable core transport logic.
pub trait PeerDiscovery: Send + Sync {
    fn advertise(&self, ad: &DiscoveryAdvertisement) -> Result<(), String>;
    fn discover(&self) -> Result<Vec<DiscoveredPeer>, String>;
}

/// Deterministic loopback/LAN peer list used by headless tests and manual IP pairing.
pub struct StaticDiscovery {
    peers: Vec<DiscoveredPeer>,
}

impl StaticDiscovery {
    pub fn with_peer(
        device_id: impl Into<String>,
        device_name: impl Into<String>,
        address: SocketAddr,
        connection_kind: ConnectionKind,
    ) -> Self {
        Self {
            peers: vec![DiscoveredPeer {
                device_id: device_id.into(),
                device_name: device_name.into(),
                address,
                connection_kind,
            }],
        }
    }
}

impl PeerDiscovery for StaticDiscovery {
    fn advertise(&self, _ad: &DiscoveryAdvertisement) -> Result<(), String> {
        Ok(())
    }

    fn discover(&self) -> Result<Vec<DiscoveredPeer>, String> {
        Ok(self.peers.clone())
    }
}

//! Local LAN IPv4 detection and mDNS (`_deskbridge._tcp.local.`) advertiser.

use std::net::{IpAddr, Ipv4Addr, UdpSocket};

use mdns_sd::{ServiceDaemon, ServiceInfo};

use crate::MDNS_SERVICE_TYPE;

/// Returns candidate local LAN IPv4 addresses (primary outbound route first).
pub fn list_local_ipv4s() -> Vec<String> {
    let mut ips = Vec::new();
    // UDP connect does not transmit packets; it asks the OS routing table for the default LAN IP.
    for probe in ["192.168.1.1:80", "10.0.0.1:80", "8.8.8.8:80"] {
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
            if sock.connect(probe).is_ok() {
                if let Ok(addr) = sock.local_addr() {
                    if let IpAddr::V4(v4) = addr.ip() {
                        if !v4.is_loopback() && !v4.is_unspecified() {
                            let s = v4.to_string();
                            if !ips.contains(&s) {
                                ips.push(s);
                            }
                        }
                    }
                }
            }
        }
    }
    if ips.is_empty() {
        ips.push(Ipv4Addr::LOCALHOST.to_string());
    }
    ips
}

pub struct MdnsAdvertiser {
    daemon: ServiceDaemon,
    fullname: String,
}

impl MdnsAdvertiser {
    pub fn start(
        device_id: &str,
        device_name: &str,
        control_port: u16,
        udp_port: u16,
        ip: &str,
        version: &str,
    ) -> Result<Self, String> {
        let daemon = ServiceDaemon::new().map_err(|e| format!("mdns init: {e}"))?;
        let host_label = format!("{device_id}.local.");
        let props = [
            ("id", device_id),
            ("name", device_name),
            ("udp", &udp_port.to_string()),
            ("ver", version),
        ];
        let info = ServiceInfo::new(
            MDNS_SERVICE_TYPE,
            device_name,
            &host_label,
            ip,
            control_port,
            &props[..],
        )
        .map_err(|e| format!("mdns service info: {e}"))?;
        let fullname = info.get_fullname().to_string();
        daemon
            .register(info)
            .map_err(|e| format!("mdns register: {e}"))?;
        Ok(Self { daemon, fullname })
    }
}

impl Drop for MdnsAdvertiser {
    fn drop(&mut self) {
        let _ = self.daemon.unregister(&self.fullname);
        let _ = self.daemon.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn list_local_ipv4s_returns_non_empty() {
        let ips = list_local_ipv4s();
        assert!(!ips.is_empty());
        assert!(ips[0].parse::<Ipv4Addr>().is_ok());
    }
}

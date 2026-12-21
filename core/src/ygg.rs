//! Direct integration of the pinned yggdrasil-lite library.

use yggdrasil_lite::{Address, CandidateSource, Endpoint, TcpEvent};

pub struct YggRuntime {
    endpoint: Endpoint,
}

impl YggRuntime {
    pub fn open(seed: [u8; 32], target_outbound: usize, lan_slots: usize) -> Self {
        Self {
            endpoint: Endpoint::new_with_lan(seed, None, target_outbound, lan_slots),
        }
    }

    pub fn address(&self) -> Address {
        self.endpoint.address()
    }

    pub fn address_hex(&self) -> String {
        self.address()
            .0
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect()
    }

    pub fn listen(&mut self, port: u16) {
        self.endpoint.tcp_listen(port);
    }

    pub fn connect(&mut self, address: &Address, port: u16) -> Option<u32> {
        self.endpoint.tcp_connect(address, port)
    }

    pub fn event(&mut self) -> Option<TcpEvent> {
        self.endpoint.tcp_event()
    }

    pub fn read(&mut self, id: u32, buffer: &mut [u8]) -> usize {
        self.endpoint.tcp_read(id, buffer)
    }

    pub fn write(&mut self, id: u32, data: &[u8]) -> usize {
        self.endpoint.tcp_write(id, data)
    }

    pub fn close(&mut self, id: u32) {
        self.endpoint.tcp_close(id);
    }

    pub fn add_peer(&mut self, uri: &str, lan: bool) -> Result<bool, String> {
        let source = if lan {
            CandidateSource::Discovered
        } else {
            CandidateSource::Config
        };
        self.endpoint
            .add_peer_uri(uri, source)
            .map_err(|error| error.to_string())
    }

    pub fn peer_count(&self) -> usize {
        self.endpoint.peer_count()
    }
}

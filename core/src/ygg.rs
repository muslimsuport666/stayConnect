//! Direct integration of the pinned yggdrasil-lite library.

use rand::rngs::OsRng;
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use yggdrasil_lite::{Action, Address, CandidateSource, Endpoint, TcpEvent};

pub struct YggRuntime {
    endpoint: Arc<Mutex<Endpoint>>,
    connected: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl YggRuntime {
    pub fn open(seed: [u8; 32], target_outbound: usize, lan_slots: usize) -> Self {
        let endpoint = Arc::new(Mutex::new(Endpoint::new_with_lan(seed, None, target_outbound, lan_slots)));
        let connected = Arc::new(AtomicUsize::new(0));
        let stop = Arc::new(AtomicBool::new(false));
        let thread_endpoint = Arc::clone(&endpoint);
        let thread_connected = Arc::clone(&connected);
        let thread_stop = Arc::clone(&stop);
        let thread = thread::spawn(move || {
            let mut rng = OsRng;
            let mut streams: HashMap<usize, TcpStream> = HashMap::new();
            let started = Instant::now();
            while !thread_stop.load(Ordering::Relaxed) {
                let now = started.elapsed().as_millis() as u64;
                let actions = {
                    let mut endpoint = thread_endpoint.lock().unwrap();
                    endpoint.poll(now, &mut rng)
                };
                for action in actions {
                    match action {
                        Action::Dial { slot, uri } => {
                            if uri.is_tls() {
                                continue;
                            }
                            let endpoint = Arc::clone(&thread_endpoint);
                            let stream = uri.host_port().to_socket_addrs().ok()
                                .and_then(|mut addresses| addresses.next())
                                .and_then(|address| TcpStream::connect_timeout(&address, Duration::from_secs(5)).ok());
                            let mut endpoint = endpoint.lock().unwrap();
                            match stream {
                                Some(stream) => {
                                    let _ = stream.set_nodelay(true);
                                    let _ = stream.set_read_timeout(Some(Duration::from_millis(100)));
                                    streams.insert(slot, stream);
                                    for next in endpoint.on_transport_up(slot, now) {
                                        Self::run_action(&mut streams, &next);
                                    }
                                }
                                None => endpoint.on_transport_failed(slot, now),
                            }
                        }
                        Action::Write { slot, data } => {
                            if let Some(stream) = streams.get_mut(&slot) {
                                let _ = stream.write_all(&data);
                            }
                        }
                        Action::Close { slot } => {
                            streams.remove(&slot);
                        }
                    }
                }

                let reads: Vec<(usize, Vec<u8>)> = streams.iter_mut().filter_map(|(&slot, stream)| {
                    let mut buffer = [0u8; 8192];
                    match stream.read(&mut buffer) {
                        Ok(0) => None,
                        Ok(size) => Some((slot, buffer[..size].to_vec())),
                        Err(_) => None,
                    }
                }).collect();
                for (slot, data) in reads {
                    let actions = {
                        let mut endpoint = thread_endpoint.lock().unwrap();
                        endpoint.on_bytes(slot, &data, now, &mut rng)
                    };
                    for action in actions {
                        Self::run_action(&mut streams, &action);
                    }
                }
                thread_connected.store(thread_endpoint.lock().unwrap().peer_count(), Ordering::Relaxed);
                thread::sleep(Duration::from_millis(100));
            }
        });
        Self { endpoint, connected, stop, thread: Some(thread) }
    }

    fn run_action(streams: &mut HashMap<usize, TcpStream>, action: &Action) {
        match action {
            Action::Write { slot, data } => {
                if let Some(stream) = streams.get_mut(slot) {
                    let _ = stream.write_all(data);
                }
            }
            Action::Close { slot } => { streams.remove(slot); }
            Action::Dial { .. } => {}
        }
    }

    pub fn address(&self) -> Address {
        self.endpoint.lock().unwrap().address()
    }

    pub fn address_hex(&self) -> String {
        self.address()
            .0
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect()
    }

    pub fn listen(&mut self, port: u16) {
        self.endpoint.lock().unwrap().tcp_listen(port);
    }

    pub fn connect(&mut self, address: &Address, port: u16) -> Option<u32> {
        self.endpoint.lock().unwrap().tcp_connect(address, port)
    }

    pub fn event(&mut self) -> Option<TcpEvent> {
        self.endpoint.lock().unwrap().tcp_event()
    }

    pub fn read(&mut self, id: u32, buffer: &mut [u8]) -> usize {
        self.endpoint.lock().unwrap().tcp_read(id, buffer)
    }

    pub fn write(&mut self, id: u32, data: &[u8]) -> usize {
        self.endpoint.lock().unwrap().tcp_write(id, data)
    }

    pub fn close(&mut self, id: u32) {
        self.endpoint.lock().unwrap().tcp_close(id);
    }

    pub fn import_peer_list(&mut self, json: &[u8]) -> usize {
        self.endpoint.lock().unwrap().import_peer_list(json, CandidateSource::Config)
    }

    pub fn add_peer(&mut self, uri: &str, lan: bool) -> Result<bool, String> {
        let source = if lan {
            CandidateSource::Discovered
        } else {
            CandidateSource::Config
        };
        self.endpoint
            .lock().unwrap()
            .add_peer_uri(uri, source)
            .map_err(|error| error.to_string())
    }

    pub fn peer_count(&self) -> usize {
        self.connected.load(Ordering::Relaxed)
    }

    pub fn peer_count_handle(&self) -> Arc<AtomicUsize> {
        Arc::clone(&self.connected)
    }
}

impl Drop for YggRuntime {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::YggRuntime;

    #[test]
    fn public_peer_json_imports_tcp_candidate() {
        let mut runtime = YggRuntime::open([7u8; 32], 3, 0);
        let json = br#"{"test.md":{"tcp://127.0.0.1:1514":{"up":true,"key":"2a038bfcc812ef82f0e4a936ccc065553b5beab0e566e2c48830eede873fdcc3","response_ms":100}}}"#;
        assert!(runtime.import_peer_list(json) > 0);
    }
}

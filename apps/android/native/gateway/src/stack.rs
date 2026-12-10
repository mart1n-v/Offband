use smoltcp::iface::{Config, Interface, SocketHandle, SocketSet};
use smoltcp::phy::{Device, DeviceCapabilities, Medium, RxToken, TxToken};
use smoltcp::socket::tcp;
use smoltcp::time::{Duration, Instant};
use smoltcp::wire::{
    HardwareAddress, IpCidr, IpListenEndpoint, IpProtocol, Ipv4Address, Ipv4Packet, TcpPacket,
    UdpPacket,
};
use socket2::{Domain, Protocol, Socket, Type};
use std::collections::{HashMap, VecDeque};
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, Shutdown, SocketAddrV4, TcpStream, UdpSocket};
use std::time::Instant as Clock;

const CLIENT: Ipv4Address = Ipv4Address::new(10, 77, 0, 2);
const ROUTER: Ipv4Address = Ipv4Address::new(10, 77, 0, 1);
const MTU: usize = 1280;
const MAX_PACKETS: usize = 24;
const MAX_TCP: usize = 24;
const MAX_UDP: usize = 24;

#[derive(Clone, Copy, Eq, Hash, PartialEq)]
struct Flow {
    client_port: u16,
    remote: SocketAddrV4,
}

struct TcpFlow {
    handle: SocketHandle,
    stream: Option<TcpStream>,
    pending_connect: bool,
    upload_closed: bool,
    download_closed: bool,
    created: Instant,
}

struct UdpFlow {
    socket: UdpSocket,
    touched: Instant,
}

pub struct Gateway {
    network: u64,
    started: Clock,
    device: PacketDevice,
    iface: Interface,
    sockets: SocketSet<'static>,
    tcp: HashMap<Flow, TcpFlow>,
    udp: HashMap<Flow, UdpFlow>,
    #[cfg(test)]
    test_upstream: Option<SocketAddrV4>,
}

impl Gateway {
    pub fn new(network: u64, seed: u64) -> Self {
        let mut device = PacketDevice::default();
        let mut config = Config::new(HardwareAddress::Ip);
        config.random_seed = seed;
        let mut iface = Interface::new(config, &mut device, Instant::ZERO);
        iface.update_ip_addrs(|addresses| addresses.push(IpCidr::new(ROUTER.into(), 24)).unwrap());
        iface.routes_mut().add_default_ipv4_route(ROUTER).unwrap();
        iface.set_any_ip(true);
        Self {
            network,
            started: Clock::now(),
            device,
            iface,
            sockets: SocketSet::new(Vec::new()),
            tcp: HashMap::new(),
            udp: HashMap::new(),
            #[cfg(test)]
            test_upstream: None,
        }
    }

    fn now(&self) -> Instant {
        Instant::from_millis(self.started.elapsed().as_millis() as i64)
    }

    pub fn offer(&mut self, bytes: &[u8]) -> bool {
        let Ok(ip) = Ipv4Packet::new_checked(bytes) else {
            return false;
        };
        if bytes.len() > MTU
            || ip.version() != 4
            || usize::from(ip.total_len()) != bytes.len()
            || ip.src_addr() != CLIENT
            || ip.more_frags()
            || ip.frag_offset() != 0
            || !ip.verify_checksum()
            || !is_public(ip.dst_addr())
        {
            return false;
        }
        let now = self.now();
        match ip.next_header() {
            IpProtocol::Tcp => {
                if self.device.output.len() >= MAX_PACKETS || self.device.input.len() >= MAX_PACKETS
                {
                    return false;
                }
                let Ok(segment) = TcpPacket::new_checked(ip.payload()) else {
                    return false;
                };
                let flow = Flow {
                    client_port: segment.src_port(),
                    remote: SocketAddrV4::new(ip.dst_addr(), segment.dst_port()),
                };
                if flow.client_port == 0 || flow.remote.port() == 0 {
                    return false;
                }
                if segment.syn()
                    && !segment.ack()
                    && segment.verify_checksum(&CLIENT.into(), &ip.dst_addr().into())
                {
                    self.listen(flow, now);
                }
                self.device.input.push_back(bytes.to_vec());
                // Consume each SYN before accepting another flow for the same destination.
                self.iface.poll(now, &mut self.device, &mut self.sockets);
                true
            }
            IpProtocol::Udp => {
                let Ok(datagram) = UdpPacket::new_checked(ip.payload()) else {
                    return false;
                };
                if !datagram.verify_checksum(&CLIENT.into(), &ip.dst_addr().into()) {
                    return false;
                }
                self.send_udp(ip.dst_addr(), &datagram, now)
            }
            _ => false,
        }
    }

    fn listen(&mut self, key: Flow, now: Instant) {
        if self.tcp.len() >= MAX_TCP || self.tcp.contains_key(&key) {
            return;
        }
        let mut local = tcp::Socket::new(
            tcp::SocketBuffer::new(vec![0; 8 * MTU]),
            tcp::SocketBuffer::new(vec![0; 4 * MTU]),
        );
        local.set_timeout(Some(Duration::from_secs(120)));
        local.set_ack_delay(None);
        if local
            .listen(IpListenEndpoint {
                addr: Some((*key.remote.ip()).into()),
                port: key.remote.port(),
            })
            .is_ok()
        {
            self.tcp.insert(
                key,
                TcpFlow {
                    handle: self.sockets.add(local),
                    stream: None,
                    pending_connect: false,
                    upload_closed: false,
                    download_closed: false,
                    created: now,
                },
            );
        }
    }

    fn send_udp(&mut self, address: Ipv4Addr, datagram: &UdpPacket<&[u8]>, now: Instant) -> bool {
        let key = Flow {
            client_port: datagram.src_port(),
            remote: SocketAddrV4::new(address, datagram.dst_port()),
        };
        if key.client_port == 0 || key.remote.port() == 0 {
            return false;
        }
        if !self.udp.contains_key(&key) {
            if self.udp.len() >= MAX_UDP {
                return false;
            }
            #[cfg(test)]
            let remote = self.test_upstream.unwrap_or(key.remote);
            #[cfg(not(test))]
            let remote = key.remote;
            let Ok(socket) = connect_udp(self.network, remote) else {
                return false;
            };
            self.udp.insert(
                key,
                UdpFlow {
                    socket,
                    touched: now,
                },
            );
        }
        let flow = self.udp.get_mut(&key).unwrap();
        flow.touched = now;
        flow.socket.send(datagram.payload()).is_ok()
    }

    pub fn poll(&mut self) -> Option<Vec<u8>> {
        let now = self.now();
        self.iface.poll(now, &mut self.device, &mut self.sockets);
        #[cfg(test)]
        let test_upstream = self.test_upstream;
        self.tcp.retain(|key, flow| {
            let local = self.sockets.get_mut::<tcp::Socket>(flow.handle);
            #[cfg(test)]
            let remote = test_upstream.unwrap_or(key.remote);
            #[cfg(not(test))]
            let remote = key.remote;
            advance_tcp(self.network, remote, flow, local, now);
            if local.state() == tcp::State::Closed {
                // Allow the interface one poll to emit a pending reset before releasing the slot.
                self.iface.poll(now, &mut self.device, &mut self.sockets);
                self.sockets.remove(flow.handle);
                false
            } else {
                true
            }
        });
        self.udp.retain(|key, flow| {
            if self.device.output.len() < MAX_PACKETS {
                let mut payload = [0; MTU - 28 + 1];
                match flow.socket.recv(&mut payload) {
                    Ok(size) => {
                        if size < payload.len() {
                            self.device
                                .output
                                .push_back(udp_reply(*key, &payload[..size]));
                        }
                        flow.touched = now;
                    }
                    Err(error) if error.kind() == io::ErrorKind::WouldBlock => {}
                    Err(_) => return false,
                }
            }
            now - flow.touched < Duration::from_secs(30)
        });
        self.iface.poll(now, &mut self.device, &mut self.sockets);
        self.device.output.pop_front()
    }
}

fn advance_tcp(
    network: u64,
    remote: SocketAddrV4,
    flow: &mut TcpFlow,
    local: &mut tcp::Socket,
    now: Instant,
) {
    if local.state() == tcp::State::Closed || local.state() == tcp::State::TimeWait {
        flow.stream = None;
        return;
    }
    if flow.stream.is_none() {
        if local.state() == tcp::State::Established || local.state() == tcp::State::CloseWait {
            match connect_tcp(network, remote) {
                Ok((stream, pending)) => {
                    flow.stream = Some(stream);
                    flow.pending_connect = pending;
                }
                Err(_) => local.abort(),
            }
        } else if now - flow.created > Duration::from_secs(20) {
            local.abort();
        }
    }
    let Some(stream) = flow.stream.as_mut() else {
        return;
    };
    if flow.pending_connect {
        match stream.take_error() {
            Ok(None) if stream.peer_addr().is_ok() => flow.pending_connect = false,
            Ok(None) if now - flow.created <= Duration::from_secs(20) => return,
            _ => {
                local.abort();
                return;
            }
        }
    }
    if local.can_recv() {
        let wrote = local.recv(|bytes| match stream.write(bytes) {
            Ok(n) => (n, true),
            Err(error)
                if matches!(
                    error.kind(),
                    io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                ) =>
            {
                (0, true)
            }
            Err(_) => (0, false),
        });
        if wrote == Ok(false) {
            local.abort();
            return;
        }
    }
    if !local.may_recv() && !flow.upload_closed {
        let _ = stream.shutdown(Shutdown::Write);
        flow.upload_closed = true;
    }
    if local.can_send() && !flow.download_closed {
        let outcome = local.send(|output| {
            if output.is_empty() {
                return (0, None);
            }
            match stream.read(output) {
                Ok(0) => (0, Some(true)),
                Ok(size) => (size, None),
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                    ) =>
                {
                    (0, None)
                }
                Err(_) => (0, Some(false)),
            }
        });
        match outcome {
            Ok(Some(true)) => {
                local.close();
                flow.download_closed = true;
            }
            Ok(Some(false)) => local.abort(),
            _ => {}
        }
    }
}

fn udp_reply(flow: Flow, payload: &[u8]) -> Vec<u8> {
    udp_packet(
        *flow.remote.ip(),
        CLIENT,
        flow.remote.port(),
        flow.client_port,
        payload,
    )
}

fn udp_packet(
    src: Ipv4Addr,
    dst: Ipv4Addr,
    src_port: u16,
    dst_port: u16,
    payload: &[u8],
) -> Vec<u8> {
    let mut buffer = vec![0; 28 + payload.len()];
    let mut ip = Ipv4Packet::new_unchecked(&mut buffer[..]);
    ip.set_version(4);
    ip.set_header_len(20);
    ip.set_total_len((28 + payload.len()) as u16);
    ip.set_hop_limit(64);
    ip.set_next_header(IpProtocol::Udp);
    ip.set_src_addr(src);
    ip.set_dst_addr(dst);
    ip.fill_checksum();
    let mut udp = UdpPacket::new_unchecked(ip.payload_mut());
    udp.set_src_port(src_port);
    udp.set_dst_port(dst_port);
    udp.set_len((8 + payload.len()) as u16);
    udp.payload_mut().copy_from_slice(payload);
    udp.fill_checksum(&src.into(), &dst.into());
    buffer
}

fn is_public(ip: Ipv4Addr) -> bool {
    let [a, b, c, _] = ip.octets();
    !matches!(
        (a, b, c),
        (0 | 10 | 127 | 224..=255, _, _)
            | (100, 64..=127, _)
            | (169, 254, _)
            | (172, 16..=31, _)
            | (192, 0, 0 | 2)
            | (192, 88, 99)
            | (192, 168, _)
            | (198, 18 | 19, _)
            | (198, 51, 100)
            | (203, 0, 113)
    )
}

fn connect_tcp(network: u64, remote: SocketAddrV4) -> io::Result<(TcpStream, bool)> {
    let socket = upstream_socket(network, Type::STREAM, Protocol::TCP)?;
    let pending = match socket.connect(&remote.into()) {
        Ok(()) => false,
        Err(error) if connect_in_progress(&error) => true,
        Err(error) => return Err(error),
    };
    socket.set_nodelay(true)?;
    Ok((socket.into(), pending))
}

fn connect_in_progress(error: &io::Error) -> bool {
    #[cfg(unix)]
    if error.raw_os_error() == Some(libc::EINPROGRESS) {
        return true;
    }
    error.kind() == io::ErrorKind::WouldBlock
}

fn connect_udp(network: u64, remote: SocketAddrV4) -> io::Result<UdpSocket> {
    let socket = upstream_socket(network, Type::DGRAM, Protocol::UDP)?;
    socket.connect(&remote.into())?;
    Ok(socket.into())
}

fn upstream_socket(network: u64, kind: Type, protocol: Protocol) -> io::Result<Socket> {
    let socket = Socket::new(Domain::IPV4, kind, Some(protocol))?;
    socket.set_nonblocking(true)?;
    bind_network(&socket, network)?;
    Ok(socket)
}

#[cfg(target_os = "android")]
fn bind_network(socket: &Socket, network: u64) -> io::Result<()> {
    use std::os::fd::AsRawFd;
    #[link(name = "android")]
    extern "C" {
        fn android_setsocknetwork(network: u64, fd: i32) -> i32;
    }
    if unsafe { android_setsocknetwork(network, socket.as_raw_fd()) } == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

#[cfg(not(target_os = "android"))]
fn bind_network(_: &Socket, _: u64) -> io::Result<()> {
    Ok(())
}

#[derive(Default)]
struct PacketDevice {
    input: VecDeque<Vec<u8>>,
    output: VecDeque<Vec<u8>>,
}

struct PacketIn(Vec<u8>);
struct PacketOut<'a>(&'a mut VecDeque<Vec<u8>>);

impl RxToken for PacketIn {
    fn consume<R, F: FnOnce(&[u8]) -> R>(self, read: F) -> R {
        read(&self.0)
    }
}

impl TxToken for PacketOut<'_> {
    fn consume<R, F: FnOnce(&mut [u8]) -> R>(self, size: usize, write: F) -> R {
        let mut packet = vec![0; size];
        let result = write(&mut packet);
        self.0.push_back(packet);
        result
    }
}

impl Device for PacketDevice {
    type RxToken<'a> = PacketIn;
    type TxToken<'a> = PacketOut<'a>;

    fn receive(&mut self, _: Instant) -> Option<(PacketIn, PacketOut<'_>)> {
        if self.output.len() >= MAX_PACKETS {
            return None;
        }
        Some((
            PacketIn(self.input.pop_front()?),
            PacketOut(&mut self.output),
        ))
    }

    fn transmit(&mut self, _: Instant) -> Option<PacketOut<'_>> {
        (self.output.len() < MAX_PACKETS).then_some(PacketOut(&mut self.output))
    }

    fn capabilities(&self) -> DeviceCapabilities {
        let mut capabilities = DeviceCapabilities::default();
        capabilities.medium = Medium::Ip;
        capabilities.max_transmission_unit = MTU;
        capabilities
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;
    use std::time::Duration as Wait;

    const PUBLIC: Ipv4Addr = Ipv4Addr::new(1, 1, 1, 1);

    #[test]
    fn udp_round_trip_and_private_address_block() {
        let upstream = UdpSocket::bind("127.0.0.1:0").unwrap();
        upstream.set_read_timeout(Some(Wait::from_secs(2))).unwrap();
        let mut gateway = Gateway::new(0, 7);
        gateway.test_upstream = Some(as_ipv4(upstream.local_addr().unwrap()));
        assert!(!gateway.offer(&udp_packet(
            CLIENT,
            Ipv4Addr::LOCALHOST,
            49152,
            53,
            b"blocked"
        )));
        assert!(gateway.offer(&udp_packet(CLIENT, PUBLIC, 49152, 53, b"query")));
        let mut bytes = [0; 32];
        let (size, from) = upstream.recv_from(&mut bytes).unwrap();
        assert_eq!(&bytes[..size], b"query");
        upstream.send_to(b"answer", from).unwrap();
        let deadline = Clock::now() + Wait::from_secs(2);
        loop {
            if let Some(packet) = gateway.poll() {
                let ip = Ipv4Packet::new_checked(&packet[..]).unwrap();
                assert!(ip.verify_checksum());
                assert_eq!((ip.src_addr(), ip.dst_addr()), (PUBLIC, CLIENT));
                let udp = UdpPacket::new_checked(ip.payload()).unwrap();
                assert!(udp.verify_checksum(&PUBLIC.into(), &CLIENT.into()));
                assert_eq!(
                    (udp.src_port(), udp.dst_port(), udp.payload()),
                    (53, 49152, &b"answer"[..])
                );
                return;
            }
            assert!(
                Clock::now() < deadline,
                "UDP answer never returned to the mesh client"
            );
            thread::sleep(Wait::from_millis(2));
        }
    }

    #[test]
    fn tcp_round_trip_after_losing_first_syn_ack() {
        let upstream = TcpListener::bind("127.0.0.1:0").unwrap();
        upstream.set_nonblocking(true).unwrap();
        let mut gateway = Gateway::new(0, 19);
        gateway.test_upstream = Some(as_ipv4(upstream.local_addr().unwrap()));
        let mut device = PacketDevice::default();
        let mut interface =
            Interface::new(Config::new(HardwareAddress::Ip), &mut device, Instant::ZERO);
        interface
            .update_ip_addrs(|addresses| addresses.push(IpCidr::new(CLIENT.into(), 24)).unwrap());
        interface
            .routes_mut()
            .add_default_ipv4_route(ROUTER)
            .unwrap();
        let mut sockets = SocketSet::new(Vec::new());
        let mut tcp = tcp::Socket::new(
            tcp::SocketBuffer::new(vec![0; 2048]),
            tcp::SocketBuffer::new(vec![0; 2048]),
        );
        tcp.connect(interface.context(), (PUBLIC, 443), 49153)
            .unwrap();
        let handle = sockets.add(tcp);
        let started = Clock::now();
        let mut lost_first = false;
        let mut sent = false;
        let mut server = None;
        while started.elapsed() < Wait::from_secs(5) {
            let now = Instant::from_millis(started.elapsed().as_millis() as i64);
            interface.poll(now, &mut device, &mut sockets);
            while let Some(packet) = device.output.pop_front() {
                assert!(gateway.offer(&packet));
            }
            while let Some(packet) = gateway.poll() {
                if lost_first {
                    device.input.push_back(packet);
                } else {
                    lost_first = true;
                }
            }
            if server.is_none() {
                if let Ok((stream, _)) = upstream.accept() {
                    stream.set_nonblocking(true).unwrap();
                    server = Some(stream);
                }
            }
            let local = sockets.get_mut::<tcp::Socket>(handle);
            if !sent && local.can_send() {
                assert_eq!(local.send_slice(b"from client").unwrap(), 11);
                sent = true;
            }
            if let Some(stream) = server.as_mut() {
                let mut request = [0; 32];
                if let Ok(size) = stream.read(&mut request) {
                    assert_eq!(&request[..size], b"from client");
                    stream.write_all(b"from server").unwrap();
                    server = None;
                }
            }
            if local.can_recv() {
                let mut reply = [0; 32];
                let size = local.recv_slice(&mut reply).unwrap();
                assert_eq!(&reply[..size], b"from server");
                return;
            }
            thread::sleep(Wait::from_millis(2));
        }
        panic!("TCP connection failed to recover and return upstream data");
    }

    fn as_ipv4(address: std::net::SocketAddr) -> SocketAddrV4 {
        match address {
            std::net::SocketAddr::V4(address) => address,
            _ => unreachable!("test listens on IPv4 loopback"),
        }
    }
}

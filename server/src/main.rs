//! location-mqtt-broker — a small standalone MQTT 3.1.1 broker in pure Rust.
//!
//! Event-driven: a single thread runs an epoll loop over non-blocking
//! sockets (Linux epoll via FFI), so thousands of mostly-idle
//! connections cost a little memory each and no threads.
//!
//! Supported: CONNECT/CONNACK (with Last Will), SUBSCRIBE/SUBACK,
//! UNSUBSCRIBE/UNSUBACK, PUBLISH QoS 0/1 (QoS 2 accepted, forwarded once),
//! retained messages, wildcard topics (+ and #), PINGREQ/PINGRESP,
//! keep-alive enforcement, duplicate client-id takeover.
//!
//! Usage: location-mqtt-broker [--bind 0.0.0.0] [--port 18883]
//!          [--tls-port 8883 --tls-cert cert.pem --tls-key key.pem]
//!        MQTT_PORT / MQTT_BIND / MQTT_TLS_PORT / MQTT_TLS_CERT /
//!        MQTT_TLS_KEY environment variables also work. The plain and
//!        TLS listeners run side by side; omit --tls-* for plain only.
//!
//! NOTE: no auth. Anyone who can reach a port can publish/subscribe.
//! The app encrypts payloads end-to-end (AES-256-GCM), so the broker
//! only ever sees ciphertext and metadata; TLS additionally hides the
//! metadata from the network path.

use std::collections::HashMap;
use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::unix::io::AsRawFd;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const MAX_PACKET: usize = 1_048_576; // 1 MiB
const MAX_CLIENTS: usize = 10_000;
const MAX_OUTBUF: usize = 4 * 1_048_576; // drop clients that stop reading

fn log(msg: &str) {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    println!("[{}] {}", secs, msg);
    let _ = io::stdout().flush();
}

// ---------- epoll FFI (libc, no crates) ----------

const EPOLLIN: u32 = 0x001;
const EPOLLOUT: u32 = 0x004;
const EPOLLERR: u32 = 0x008;
const EPOLLHUP: u32 = 0x010;
const EPOLL_CTL_ADD: i32 = 1;
const EPOLL_CTL_DEL: i32 = 2;
const EPOLL_CTL_MOD: i32 = 3;
const O_NONBLOCK: i32 = 0o4000;
const F_GETFL: i32 = 3;
const F_SETFL: i32 = 4;

#[repr(C)]
#[derive(Clone, Copy)]
struct EpollEvent {
    events: u32,
    data: u64,
}

extern "C" {
    fn epoll_create1(flags: i32) -> i32;
    fn epoll_ctl(epfd: i32, op: i32, fd: i32, event: *mut EpollEvent) -> i32;
    fn epoll_wait(epfd: i32, events: *mut EpollEvent, maxevents: i32, timeout: i32) -> i32;
    fn fcntl(fd: i32, cmd: i32, ...) -> i32;
}

fn set_nonblocking(fd: i32) {
    unsafe {
        let flags = fcntl(fd, F_GETFL, 0);
        if flags >= 0 {
            fcntl(fd, F_SETFL, flags | O_NONBLOCK);
        }
    }
}

struct Epoll {
    fd: i32,
}

impl Epoll {
    fn new() -> io::Result<Self> {
        let fd = unsafe { epoll_create1(0) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Epoll { fd })
    }
    fn add(&self, fd: i32, events: u32) {
        let mut ev = EpollEvent { events, data: fd as u64 };
        unsafe { epoll_ctl(self.fd, EPOLL_CTL_ADD, fd, &mut ev) };
    }
    fn modify(&self, fd: i32, events: u32) {
        let mut ev = EpollEvent { events, data: fd as u64 };
        unsafe { epoll_ctl(self.fd, EPOLL_CTL_MOD, fd, &mut ev) };
    }
    fn remove(&self, fd: i32) {
        unsafe { epoll_ctl(self.fd, EPOLL_CTL_DEL, fd, std::ptr::null_mut()) };
    }
    fn wait(&self, timeout_ms: i32) -> Vec<EpollEvent> {
        let mut events = vec![EpollEvent { events: 0, data: 0 }; 1024];
        let n = unsafe {
            epoll_wait(self.fd, events.as_mut_ptr(), events.len() as i32, timeout_ms)
        };
        if n <= 0 {
            return Vec::new();
        }
        events.truncate(n as usize);
        events
    }
}

// ---------- MQTT helpers ----------

fn topic_matches(filter: &str, topic: &str) -> bool {
    if filter == "#" {
        return true;
    }
    let f: Vec<&str> = filter.split('/').collect();
    let t: Vec<&str> = topic.split('/').collect();
    for i in 0..f.len() {
        match f[i] {
            "#" => return true,
            "+" => {
                if i >= t.len() {
                    return false;
                }
            }
            part => {
                if i >= t.len() || t[i] != part {
                    return false;
                }
            }
        }
    }
    f.len() == t.len()
}

fn encode_remaining_length(mut len: usize, out: &mut Vec<u8>) {
    loop {
        let mut byte = (len % 128) as u8;
        len /= 128;
        if len > 0 {
            byte |= 0x80;
        }
        out.push(byte);
        if len == 0 {
            break;
        }
    }
}

fn build_packet(first_byte: u8, body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(body.len() + 5);
    out.push(first_byte);
    encode_remaining_length(body.len(), &mut out);
    out.extend_from_slice(body);
    out
}

fn build_publish(topic: &str, payload: &[u8], qos: u8, retain: bool, packet_id: u16) -> Vec<u8> {
    let mut body = Vec::with_capacity(topic.len() + payload.len() + 4);
    body.extend_from_slice(&(topic.len() as u16).to_be_bytes());
    body.extend_from_slice(topic.as_bytes());
    if qos > 0 {
        body.extend_from_slice(&packet_id.to_be_bytes());
    }
    body.extend_from_slice(payload);
    let first = 0x30 | (qos << 1) | if retain { 1 } else { 0 };
    build_packet(first, &body)
}

struct Cursor<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> Cursor<'a> {
    fn new(data: &'a [u8]) -> Self {
        Cursor { data, pos: 0 }
    }
    fn u8(&mut self) -> Option<u8> {
        let v = *self.data.get(self.pos)?;
        self.pos += 1;
        Some(v)
    }
    fn u16(&mut self) -> Option<u16> {
        let hi = self.u8()? as u16;
        let lo = self.u8()? as u16;
        Some((hi << 8) | lo)
    }
    fn bytes(&mut self, n: usize) -> Option<&'a [u8]> {
        let slice = self.data.get(self.pos..self.pos + n)?;
        self.pos += n;
        Some(slice)
    }
    fn string(&mut self) -> Option<String> {
        let len = self.u16()? as usize;
        let raw = self.bytes(len)?;
        Some(String::from_utf8_lossy(raw).into_owned())
    }
    fn binary(&mut self) -> Option<Vec<u8>> {
        let len = self.u16()? as usize;
        Some(self.bytes(len)?.to_vec())
    }
    fn remaining(&self) -> &'a [u8] {
        &self.data[self.pos.min(self.data.len())..]
    }
}

// ---------- Broker state ----------

struct Will {
    topic: String,
    payload: Vec<u8>,
    qos: u8,
    retain: bool,
}

struct Client {
    stream: TcpStream,
    tls: Option<Box<rustls::ServerConnection>>,
    inbuf: Vec<u8>,
    outbuf: Vec<u8>,
    client_id: Option<String>,
    subs: Vec<(String, u8)>,
    will: Option<Will>,
    keep_alive: u16,
    last_seen: Instant,
    next_packet_id: u16,
    want_write: bool,
}

impl Client {
    fn queue(&mut self, packet: Vec<u8>) {
        self.outbuf.extend_from_slice(&packet);
    }

    /// Read decrypted/plain bytes. Ok(0) = peer closed.
    fn read_plain(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match &mut self.tls {
            None => self.stream.read(buf),
            Some(conn) => {
                // Drain any already-decrypted plaintext first.
                match conn.reader().read(buf) {
                    Ok(n) if n > 0 => return Ok(n),
                    Ok(_) => {}
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
                    Err(e) => return Err(e),
                }
                match conn.read_tls(&mut self.stream) {
                    Ok(0) => return Ok(0),
                    Ok(_) => {}
                    Err(e) => return Err(e),
                }
                conn.process_new_packets()
                    .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
                match conn.reader().read(buf) {
                    Ok(n) => Ok(n),
                    // Handshake bytes consumed, no plaintext yet: report
                    // WouldBlock so the caller waits for more (the
                    // handshake reply is flushed via wants_write).
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                        Err(io::Error::new(io::ErrorKind::WouldBlock, "tls handshake"))
                    }
                    Err(e) => Err(e),
                }
            }
        }
    }

    /// Flush queued plaintext; returns Err on fatal write errors.
    fn write_plain(&mut self) -> io::Result<()> {
        match &mut self.tls {
            None => {
                if !self.outbuf.is_empty() {
                    let n = self.stream.write(&self.outbuf)?;
                    self.outbuf.drain(..n);
                }
                Ok(())
            }
            Some(conn) => {
                if !self.outbuf.is_empty() {
                    let n = conn.writer().write(&self.outbuf)?;
                    self.outbuf.drain(..n);
                }
                while conn.wants_write() {
                    match conn.write_tls(&mut self.stream) {
                        Ok(0) => break,
                        Ok(_) => {}
                        Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                        Err(e) => return Err(e),
                    }
                }
                Ok(())
            }
        }
    }

    fn wants_write(&self) -> bool {
        !self.outbuf.is_empty()
            || self.tls.as_ref().map_or(false, |c| c.wants_write())
    }
}

#[derive(Default)]
struct Broker {
    clients: HashMap<i32, Client>,
    by_id: HashMap<String, i32>,
    retained: HashMap<String, (Vec<u8>, u8)>,
}

impl Broker {
    fn route_publish(&mut self, topic: &str, payload: &[u8], qos: u8, retain: bool) {
        if retain {
            if payload.is_empty() {
                self.retained.remove(topic);
            } else {
                self.retained
                    .insert(topic.to_string(), (payload.to_vec(), qos));
            }
        }
        for client in self.clients.values_mut() {
            if client.client_id.is_none() {
                continue;
            }
            let mut best: Option<u8> = None;
            for (filter, sub_qos) in &client.subs {
                if topic_matches(filter, topic) {
                    let granted = (*sub_qos).min(qos);
                    best = Some(best.map_or(granted, |b: u8| b.max(granted)));
                }
            }
            if let Some(out_qos) = best {
                client.next_packet_id = client.next_packet_id.wrapping_add(1);
                if client.next_packet_id == 0 {
                    client.next_packet_id = 1;
                }
                let pid = client.next_packet_id;
                let packet = build_publish(topic, payload, out_qos, false, pid);
                client.queue(packet);
            }
        }
    }

    fn disconnect(&mut self, epoll: &Epoll, fd: i32, graceful: bool) {
        if let Some(mut client) = self.clients.remove(&fd) {
            epoll.remove(fd);
            if let Some(id) = &client.client_id {
                if self.by_id.get(id) == Some(&fd) {
                    self.by_id.remove(id);
                }
                log(&format!(
                    "client {} disconnected ({} online)",
                    id,
                    self.by_id.len()
                ));
            }
            if !graceful {
                if let Some(will) = client.will.take() {
                    self.route_publish(&will.topic, &will.payload, will.qos, will.retain);
                }
            }
            if let Some(conn) = &mut client.tls {
                conn.send_close_notify();
                let _ = conn.write_tls(&mut client.stream);
            }
            let _ = client.stream.shutdown(std::net::Shutdown::Both);
        }
    }
}

fn try_parse_packet(buf: &mut Vec<u8>) -> Result<Option<(u8, Vec<u8>)>, ()> {
    if buf.is_empty() {
        return Ok(None);
    }
    let mut multiplier: usize = 1;
    let mut remaining: usize = 0;
    let mut header_len = 1usize;
    loop {
        let Some(&b) = buf.get(header_len) else {
            return Ok(None);
        };
        header_len += 1;
        remaining += (b & 0x7F) as usize * multiplier;
        if b & 0x80 == 0 {
            break;
        }
        multiplier *= 128;
        if multiplier > 128 * 128 * 128 {
            return Err(());
        }
        if header_len > 5 {
            return Err(());
        }
    }
    if remaining > MAX_PACKET {
        return Err(());
    }
    if buf.len() < header_len + remaining {
        return Ok(None);
    }
    let first = buf[0];
    let body: Vec<u8> = buf.drain(..header_len + remaining).skip(header_len).collect();
    Ok(Some((first, body)))
}

/// Returns Some(graceful) if the client should be disconnected.
fn handle_packet(broker: &mut Broker, epoll: &Epoll, fd: i32, first: u8, body: &[u8]) -> Option<bool> {
    let packet_type = first >> 4;
    match packet_type {
        1 => {
            let mut cur = Cursor::new(body);
            let proto = cur.string()?;
            let level = cur.u8()?;
            if proto != "MQTT" || level != 4 {
                if let Some(c) = broker.clients.get_mut(&fd) {
                    c.queue(build_packet(0x20, &[0, 1]));
                }
                return Some(true);
            }
            let flags = cur.u8()?;
            let keep_alive = cur.u16()?;
            let client_id = cur.string()?;
            let will_flag = flags & 0x04 != 0;
            let will_qos = (flags >> 3) & 0x03;
            let will_retain = flags & 0x20 != 0;
            let mut will = None;
            if will_flag {
                let topic = cur.string()?;
                let payload = cur.binary()?;
                will = Some(Will { topic, payload, qos: will_qos.min(1), retain: will_retain });
            }
            if flags & 0x80 != 0 {
                let _ = cur.string();
            }
            if flags & 0x40 != 0 {
                let _ = cur.binary();
            }
            if client_id.is_empty() {
                if let Some(c) = broker.clients.get_mut(&fd) {
                    c.queue(build_packet(0x20, &[0, 2]));
                }
                return Some(true);
            }
            if let Some(&old_fd) = broker.by_id.get(&client_id) {
                if old_fd != fd {
                    log(&format!("client {} taken over by new connection", client_id));
                    broker.disconnect(epoll, old_fd, false);
                }
            }
            if broker.by_id.len() >= MAX_CLIENTS {
                if let Some(c) = broker.clients.get_mut(&fd) {
                    c.queue(build_packet(0x20, &[0, 3]));
                }
                return Some(true);
            }
            broker.by_id.insert(client_id.clone(), fd);
            if let Some(c) = broker.clients.get_mut(&fd) {
                c.client_id = Some(client_id.clone());
                c.will = will;
                c.keep_alive = keep_alive;
                c.queue(build_packet(0x20, &[0, 0]));
            }
            log(&format!(
                "client {} connected ({} online)",
                client_id,
                broker.by_id.len()
            ));
            None
        }
        3 => {
            let qos = (first >> 1) & 0x03;
            let retain = first & 0x01 != 0;
            let mut cur = Cursor::new(body);
            let topic = cur.string()?;
            let packet_id = if qos > 0 { cur.u16()? } else { 0 };
            let payload = cur.remaining().to_vec();
            broker.route_publish(&topic, &payload, qos.min(1), retain);
            if qos == 1 {
                if let Some(c) = broker.clients.get_mut(&fd) {
                    c.queue(build_packet(0x40, &packet_id.to_be_bytes()));
                }
            } else if qos == 2 {
                if let Some(c) = broker.clients.get_mut(&fd) {
                    c.queue(build_packet(0x50, &packet_id.to_be_bytes()));
                }
            }
            None
        }
        4 | 5 | 6 | 7 => {
            if packet_type == 6 {
                let mut cur = Cursor::new(body);
                if let Some(pid) = cur.u16() {
                    if let Some(c) = broker.clients.get_mut(&fd) {
                        c.queue(build_packet(0x70, &pid.to_be_bytes()));
                    }
                }
            }
            None
        }
        8 => {
            let mut cur = Cursor::new(body);
            let packet_id = cur.u16()?;
            let mut granted: Vec<u8> = Vec::new();
            let mut new_subs: Vec<(String, u8)> = Vec::new();
            while cur.pos < body.len() {
                let Some(filter) = cur.string() else { break };
                let Some(req_qos) = cur.u8() else { break };
                let g = req_qos.min(1);
                granted.push(g);
                new_subs.push((filter, g));
            }
            let retained_snapshot: Vec<(String, Vec<u8>, u8)> = broker
                .retained
                .iter()
                .filter(|(topic, _)| {
                    new_subs.iter().any(|(f, _)| topic_matches(f, topic))
                })
                .map(|(t, (p, q))| (t.clone(), p.clone(), *q))
                .collect();
            if let Some(c) = broker.clients.get_mut(&fd) {
                for (filter, g) in &new_subs {
                    c.subs.retain(|(f, _)| f != filter);
                    c.subs.push((filter.clone(), *g));
                }
                let mut suback = packet_id.to_be_bytes().to_vec();
                suback.extend_from_slice(&granted);
                c.queue(build_packet(0x90, &suback));
                for (topic, payload, rqos) in retained_snapshot {
                    let sub_qos = new_subs
                        .iter()
                        .filter(|(f, _)| topic_matches(f, &topic))
                        .map(|(_, g)| *g)
                        .max()
                        .unwrap_or(0);
                    let out_qos = sub_qos.min(rqos);
                    c.next_packet_id = c.next_packet_id.wrapping_add(1);
                    if c.next_packet_id == 0 {
                        c.next_packet_id = 1;
                    }
                    let pid = c.next_packet_id;
                    let packet = build_publish(&topic, &payload, out_qos, true, pid);
                    c.queue(packet);
                }
            }
            None
        }
        10 => {
            let mut cur = Cursor::new(body);
            let packet_id = cur.u16()?;
            let mut filters: Vec<String> = Vec::new();
            while cur.pos < body.len() {
                let Some(filter) = cur.string() else { break };
                filters.push(filter);
            }
            if let Some(c) = broker.clients.get_mut(&fd) {
                c.subs.retain(|(f, _)| !filters.contains(f));
                c.queue(build_packet(0xB0, &packet_id.to_be_bytes()));
            }
            None
        }
        12 => {
            if let Some(c) = broker.clients.get_mut(&fd) {
                c.queue(build_packet(0xD0, &[]));
            }
            None
        }
        14 => Some(true),
        _ => Some(false),
    }
}

fn flush_client(broker: &mut Broker, epoll: &Epoll, fd: i32) {
    let mut drop_client = false;
    if let Some(c) = broker.clients.get_mut(&fd) {
        if c.outbuf.len() > MAX_OUTBUF {
            drop_client = true;
        } else {
            match c.write_plain() {
                Ok(()) => {}
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
                Err(_) => drop_client = true,
            }
        }
        let want_write = c.wants_write();
        if want_write != c.want_write && !drop_client {
            c.want_write = want_write;
            epoll.modify(fd, EPOLLIN | if want_write { EPOLLOUT } else { 0 });
        }
    }
    if drop_client {
        broker.disconnect(epoll, fd, false);
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let mut bind = std::env::var("MQTT_BIND").unwrap_or_else(|_| "0.0.0.0".to_string());
    let mut port: u16 = std::env::var("MQTT_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(18883);
    let mut tls_port: u16 = std::env::var("MQTT_TLS_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8883);
    let mut tls_cert = std::env::var("MQTT_TLS_CERT").ok();
    let mut tls_key = std::env::var("MQTT_TLS_KEY").ok();
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--bind" if i + 1 < args.len() => {
                bind = args[i + 1].clone();
                i += 2;
            }
            "--port" if i + 1 < args.len() => {
                port = args[i + 1].parse().unwrap_or(port);
                i += 2;
            }
            "--tls-port" if i + 1 < args.len() => {
                tls_port = args[i + 1].parse().unwrap_or(tls_port);
                i += 2;
            }
            "--tls-cert" if i + 1 < args.len() => {
                tls_cert = Some(args[i + 1].clone());
                i += 2;
            }
            "--tls-key" if i + 1 < args.len() => {
                tls_key = Some(args[i + 1].clone());
                i += 2;
            }
            _ => i += 1,
        }
    }

    let tls_config: Option<Arc<rustls::ServerConfig>> = match (&tls_cert, &tls_key) {
        (Some(cert_path), Some(key_path)) => {
            let cert_file = std::fs::File::open(cert_path).unwrap_or_else(|e| {
                eprintln!("cannot open TLS cert {}: {}", cert_path, e);
                std::process::exit(1);
            });
            let mut cert_reader = io::BufReader::new(cert_file);
            let certs: Vec<_> = rustls_pemfile::certs(&mut cert_reader)
                .collect::<Result<_, _>>()
                .unwrap_or_else(|e| {
                    eprintln!("cannot parse TLS cert {}: {}", cert_path, e);
                    std::process::exit(1);
                });
            let key_file = std::fs::File::open(key_path).unwrap_or_else(|e| {
                eprintln!("cannot open TLS key {}: {}", key_path, e);
                std::process::exit(1);
            });
            let mut key_reader = io::BufReader::new(key_file);
            let key = rustls_pemfile::private_key(&mut key_reader)
                .ok()
                .flatten()
                .unwrap_or_else(|| {
                    eprintln!("cannot parse TLS key {}", key_path);
                    std::process::exit(1);
                });
            let provider = Arc::new(rustls::crypto::ring::default_provider());
            let config = rustls::ServerConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .expect("protocol versions")
                .with_no_client_auth()
                .with_single_cert(certs, key)
                .unwrap_or_else(|e| {
                    eprintln!("TLS config error: {}", e);
                    std::process::exit(1);
                });
            Some(Arc::new(config))
        }
        _ => None,
    };

    let listener = TcpListener::bind((bind.as_str(), port)).unwrap_or_else(|e| {
        eprintln!("cannot bind {}:{}: {}", bind, port, e);
        std::process::exit(1);
    });
    listener.set_nonblocking(true).expect("nonblocking listener");
    let listener_fd = listener.as_raw_fd();
    set_nonblocking(listener_fd);

    let tls_listener = tls_config.as_ref().map(|_| {
        let l = TcpListener::bind((bind.as_str(), tls_port)).unwrap_or_else(|e| {
            eprintln!("cannot bind TLS {}:{}: {}", bind, tls_port, e);
            std::process::exit(1);
        });
        l.set_nonblocking(true).expect("nonblocking TLS listener");
        l
    });
    let tls_listener_fd = tls_listener.as_ref().map(|l| l.as_raw_fd());

    let epoll = Epoll::new().expect("epoll_create1");
    epoll.add(listener_fd, EPOLLIN);
    if let Some(fd) = tls_listener_fd {
        set_nonblocking(fd);
        epoll.add(fd, EPOLLIN);
    }
    let mut broker = Broker::default();
    log(&format!(
        "location-mqtt-broker (event-driven) listening on {}:{} (max {} clients)",
        bind, port, MAX_CLIENTS
    ));
    if tls_config.is_some() {
        log(&format!(
            "TLS listening on {}:{} (cert {})",
            bind,
            tls_port,
            tls_cert.as_deref().unwrap_or("")
        ));
    }

    loop {
        let events = epoll.wait(1000);
        for event in events {
            let fd = event.data as i32;
            if fd == listener_fd || Some(fd) == tls_listener_fd {
                let is_tls = Some(fd) == tls_listener_fd;
                let accept_listener = if is_tls {
                    tls_listener.as_ref().unwrap()
                } else {
                    &listener
                };
                loop {
                    match accept_listener.accept() {
                        Ok((stream, _peer)) => {
                            let _ = stream.set_nodelay(true);
                            let cfd = stream.as_raw_fd();
                            set_nonblocking(cfd);
                            epoll.add(cfd, EPOLLIN);
                            let tls = if is_tls {
                                match rustls::ServerConnection::new(
                                    tls_config.clone().unwrap(),
                                ) {
                                    Ok(conn) => Some(Box::new(conn)),
                                    Err(_) => continue,
                                }
                            } else {
                                None
                            };
                            broker.clients.insert(
                                cfd,
                                Client {
                                    stream,
                                    tls,
                                    inbuf: Vec::new(),
                                    outbuf: Vec::new(),
                                    client_id: None,
                                    subs: Vec::new(),
                                    will: None,
                                    keep_alive: 0,
                                    last_seen: Instant::now(),
                                    next_packet_id: 0,
                                    want_write: false,
                                },
                            );
                        }
                        Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                        Err(_) => break,
                    }
                }
                continue;
            }

            let mut close: Option<bool> = None;
            if event.events & (EPOLLHUP | EPOLLERR) != 0 {
                close = Some(false);
            }

            if close.is_none() && event.events & EPOLLIN != 0 {
                let mut buf = [0u8; 16384];
                loop {
                    let read_result = match broker.clients.get_mut(&fd) {
                        Some(c) => c.read_plain(&mut buf),
                        None => break,
                    };
                    match read_result {
                        Ok(0) => {
                            close = Some(false);
                            break;
                        }
                        Ok(n) => {
                            if let Some(c) = broker.clients.get_mut(&fd) {
                                c.inbuf.extend_from_slice(&buf[..n]);
                                c.last_seen = Instant::now();
                                if c.inbuf.len() > MAX_PACKET + 5 {
                                    close = Some(false);
                                    break;
                                }
                            }
                            if n < buf.len() {
                                break;
                            }
                        }
                        Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                        Err(_) => {
                            close = Some(false);
                            break;
                        }
                    }
                }
                if close.is_none() {
                    loop {
                        let packet = match broker.clients.get_mut(&fd) {
                            Some(c) => try_parse_packet(&mut c.inbuf),
                            None => break,
                        };
                        match packet {
                            Ok(Some((first, body))) => {
                                if let Some(graceful) =
                                    handle_packet(&mut broker, &epoll, fd, first, &body)
                                {
                                    close = Some(graceful);
                                    break;
                                }
                                if !broker.clients.contains_key(&fd) {
                                    break;
                                }
                            }
                            Ok(None) => break,
                            Err(()) => {
                                close = Some(false);
                                break;
                            }
                        }
                    }
                }
            }

            if let Some(graceful) = close {
                if let Some(c) = broker.clients.get_mut(&fd) {
                    let _ = c.write_plain();
                }
                broker.disconnect(&epoll, fd, graceful);
                continue;
            }

            flush_client(&mut broker, &epoll, fd);
        }

        let fds: Vec<i32> = broker
            .clients
            .iter()
            .filter(|(_, c)| c.wants_write())
            .map(|(fd, _)| *fd)
            .collect();
        for fd in fds {
            flush_client(&mut broker, &epoll, fd);
        }

        let now = Instant::now();
        let timed_out: Vec<i32> = broker
            .clients
            .iter()
            .filter(|(_, c)| {
                c.keep_alive > 0
                    && now.duration_since(c.last_seen)
                        > Duration::from_millis(c.keep_alive as u64 * 1500)
            })
            .map(|(fd, _)| *fd)
            .collect();
        for fd in timed_out {
            log("keep-alive timeout, dropping client");
            broker.disconnect(&epoll, fd, false);
        }
    }
}

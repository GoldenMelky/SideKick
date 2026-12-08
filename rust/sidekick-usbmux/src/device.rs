//! [`MuxDevice`]: the userspace usbmux multiplexer bound to one iOS device.
//!
//! Responsibilities:
//! - Perform the VERSION / SETUP handshake synchronously over [`FdBulkIo`].
//! - Spawn a background read thread that parses the inbound mux stream and
//!   dispatches TCP-in-mux packets to per-connection state.
//! - Hand out [`MuxConnection`](crate::conn::MuxConnection) streams via
//!   [`MuxDevice::connect`], which drive the TCP-level handshake (SYN / SYN-ACK /
//!   ACK) and shuttle payload bytes.
//!
//! Threading model:
//! - One `std::thread` owns all inbound reads (and the ACKs / RSTs it sends).
//! - Outbound data from [`MuxConnection::poll_write`] is written synchronously on
//!   the caller's thread under a single `write_lock` (short bulk-OUT ioctls).
//! - All shared state lives in [`DeviceInner`] behind atomics / short-lived
//!   mutexes; everything is `Send + Sync` so connections cross threads.
//!
//! Protocol facts are sourced from usbmuxd `src/device.c` / `src/usb.c` and the
//! Linux kernel `drivers/usb/core/devio.c`; see `docs/PROGRESS.md`.

use std::collections::{HashMap, VecDeque};
use std::os::unix::io::RawFd;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, Ordering};
use std::sync::{Condvar, Mutex};
use std::task::Waker;
use std::time::{Duration, Instant};

use crate::framing::*;
use crate::io::{FdBulkIo, UsbEndpoints};

/// Timeout for a single bulk-IN read in the read loop. The thread wakes at this
/// cadence to check the `alive` flag; a timeout is not an error.
const READ_TIMEOUT_MS: u32 = 250;

/// Timeout for bulk-OUT writes (ACKs, data, handshake).
const WRITE_TIMEOUT_MS: u32 = 5_000;

/// Timeout for the VERSION/SETUP handshake and for a single handshake read.
const HANDSHAKE_TIMEOUT_MS: u32 = 5_000;

/// How long [`MuxDevice::connect`] waits for the device's SYN-ACK. The TCP mux
/// connection to a service port is immediate (the Trust/pairing tap happens
/// higher up, at the lockdown layer), so this is generous but bounded.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);

/// The TCP receive window we advertise to the device (bytes). Matches usbmuxd
/// (`tx_win = 131072`, wire field `131072 >> 8 == 512`).
pub(crate) const OUR_TCP_WINDOW: u32 = 131072;

/// Human-readable mux protocol name (diagnostics only).
fn proto_name(protocol: u32) -> &'static str {
    match protocol {
        proto::VERSION => "VERSION",
        proto::CONTROL => "CONTROL",
        proto::SETUP => "SETUP",
        proto::RESULT => "RESULT",
        proto::TCP => "TCP",
        _ => "UNKNOWN",
    }
}

/// First `n` bytes as hex (diagnostics on parse errors / unexpected packets).
fn hex_head(bytes: &[u8], n: usize) -> String {
    bytes
        .iter()
        .take(n)
        .map(|b| format!("{b:02x}"))
        .collect::<Vec<_>>()
        .join(" ")
}

/// Lifecycle of a single TCP-in-mux connection.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Stage {
    /// SYN sent, waiting for SYN-ACK / RST.
    Connecting,
    /// Handshake done, data can flow.
    Connected,
    /// Device answered SYN with RST (port closed / refused).
    Refused,
    /// Connection torn down (RST/FIN from device, or local close/shutdown).
    Closed,
}

/// Per-connection state shared between the read thread and the [`MuxConnection`]
/// stream. Held as `Arc<ConnInner>` in the device's connection map.
pub(crate) struct ConnInner {
    pub(crate) sport: u16,
    pub(crate) dport: u16,

    /// Connection stage + the condvar [`MuxDevice::connect`] blocks on.
    stage: Mutex<Stage>,
    stage_cv: Condvar,

    // --- TCP-level sequencing (u32, per usbmuxd `mux_connection`) ---
    /// Next sequence number we will send (starts 0; our SYN consumes 0, so data
    /// starts at 1 after the SYN-ACK).
    pub(crate) tcp_tx_seq: AtomicU32,
    /// Our ACK value sent to the device (cumulative bytes received from the
    /// device that we have ACKed).
    pub(crate) tcp_tx_ack: AtomicU32,
    /// The device's ACK of our data (advances as the device receives our bytes)
    /// — drives our send window.
    pub(crate) tcp_rx_ack: AtomicU32,
    /// The device's receive window in bytes (from `th_win << 8`).
    pub(crate) tcp_rx_win: AtomicU32,
    /// Next sequence byte we expect from the device (for cumulative ACKs).
    pub(crate) tcp_next_rx: AtomicU32,

    /// Inbound payload queue: the read thread pushes chunks, the
    /// [`MuxConnection`](crate::conn::MuxConnection) async reader pops them.
    pub(crate) inbound: Mutex<VecDeque<Vec<u8>>>,

    /// Waker for a reader parked because the inbound queue was empty. The read
    /// thread sets/wakes it when a chunk is queued.
    pub(crate) read_waker: Mutex<Option<Waker>>,

    /// Waker for a writer parked because the device's receive window was full.
    /// The read thread wakes it when `tcp_rx_ack` / `tcp_rx_win` advance.
    pub(crate) write_waker: Mutex<Option<Waker>>,

    /// Set once the connection is torn down (local or remote).
    pub(crate) closed: AtomicBool,
}

impl ConnInner {
    fn new(sport: u16, dport: u16) -> Self {
        ConnInner {
            sport,
            dport,
            stage: Mutex::new(Stage::Connecting),
            stage_cv: Condvar::new(),
            tcp_tx_seq: AtomicU32::new(0),
            tcp_tx_ack: AtomicU32::new(0),
            tcp_rx_ack: AtomicU32::new(0),
            tcp_rx_win: AtomicU32::new(0),
            tcp_next_rx: AtomicU32::new(0),
            inbound: Mutex::new(VecDeque::new()),
            read_waker: Mutex::new(None),
            write_waker: Mutex::new(None),
            closed: AtomicBool::new(false),
        }
    }

    /// Tear the connection down locally or remotely: mark closed, wake parked
    /// readers/writers, and unblock a pending `connect`.
    pub(crate) fn teardown(&self) {
        if self.closed.swap(true, Ordering::AcqRel) {
            return; // already torn down
        }
        // Wake a reader parked on an empty queue so it can observe `closed`.
        if let Some(w) = self.read_waker.lock().unwrap_or_else(|e| e.into_inner()).take() {
            w.wake();
        }
        // Wake a writer parked on a full window so it can observe `closed`.
        if let Some(w) = self.write_waker.lock().unwrap_or_else(|e| e.into_inner()).take() {
            w.wake();
        }
        // Unblock connect() if it is still waiting.
        {
            let mut stage = self.stage.lock().unwrap_or_else(|e| e.into_inner());
            if *stage == Stage::Connecting {
                *stage = Stage::Closed;
            }
        }
        self.stage_cv.notify_all();
    }

    /// Queue an inbound payload chunk and wake the async reader.
    fn push_inbound(&self, chunk: Vec<u8>) {
        self.inbound
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push_back(chunk);
        if let Some(w) = self.read_waker.lock().unwrap_or_else(|e| e.into_inner()).take() {
            w.wake();
        }
    }
}

/// State shared by every thread touching this device.
pub(crate) struct DeviceInner {
    pub(crate) io: FdBulkIo,
    /// Serialises all bulk-OUT writes (read-thread ACKs/RSTs + connection data).
    pub(crate) write_lock: Mutex<()>,
    /// Framing in effect after the handshake (V2 for any modern iOS device).
    pub(crate) framing: Framing,
    /// mux-level `tx_seq` value for outgoing packets (u16, V2 only).
    mux_tx_seq: AtomicU16,
    /// mux-level `rx_seq` value echoed back on outgoing packets (V2 only).
    /// Initialised to `0xFFFF` at SETUP, then updated from each received
    /// packet's `rx_seq` field.
    mux_rx_seq: AtomicU16,
    /// Live connections keyed by our source port.
    pub(crate) connections: Mutex<HashMap<u16, std::sync::Arc<ConnInner>>>,
    /// Source-port allocator (usbmuxd starts at 1).
    next_sport: AtomicU16,
    /// Cleared on shutdown so the read thread and `connect` bail out.
    alive: AtomicBool,
}

impl DeviceInner {
    /// Build and send one mux packet (V1 or V2 depending on negotiated framing),
    /// advancing the mux `tx_seq` for V2. Holds [`write_lock`] for the ioctl.
    fn send_mux_packet(&self, protocol: u32, body: &[u8]) -> std::io::Result<()> {
        let _guard = self
            .write_lock
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let pkt = match self.framing {
            Framing::V2 => {
                let tx = self.mux_tx_seq.fetch_add(1, Ordering::Relaxed);
                let rx = self.mux_rx_seq.load(Ordering::Relaxed);
                encode_v2_packet(protocol, tx, rx, body)
            }
            Framing::V1 => encode_v1_packet(protocol, body),
        };
        self.io.write_out(&pkt, WRITE_TIMEOUT_MS)
    }

    /// Build and send a TCP-in-mux packet for a connection.
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn send_tcp(
        &self,
        sport: u16,
        dport: u16,
        flags: u8,
        seq: u32,
        ack: u32,
        window_bytes: u32,
        payload: &[u8],
    ) -> std::io::Result<()> {
        let th = TcpHeader {
            sport,
            dport,
            seq,
            ack,
            data_offset: TCP_DATA_OFFSET_BYTE,
            flags,
            win: (window_bytes >> 8) as u16,
        };
        let body = encode_tcp_body(&th, payload);
        self.send_mux_packet(proto::TCP, &body)
    }

    /// Remove a connection from the registry (called on teardown paths and by
    /// `MuxConnection::drop`).
    pub(crate) fn remove_connection(&self, sport: u16) {
        self.connections
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&sport);
    }

    /// Dispatch one parsed inbound packet. Runs on the read thread.
    fn dispatch(&self, pkt: MuxPacket) {
        // Echo the device's rx_seq on our next outgoing packet (V2 fidelity):
        // usbmuxd `device_data_input` refreshes `dev->rx_seq` from *every* v2
        // packet, before the protocol dispatch.
        let rx_seq = match pkt {
            MuxPacket::Tcp { rx_seq, .. } => rx_seq,
            MuxPacket::Control { rx_seq, .. } => rx_seq,
            MuxPacket::Unknown { rx_seq, .. } => rx_seq,
            MuxPacket::Version(_) => None,
        };
        if let Some(rx) = rx_seq {
            self.mux_rx_seq.store(rx, Ordering::Relaxed);
        }

        match pkt {
            MuxPacket::Version(_) => {
                // VERSION responses only occur during the (synchronous) handshake;
                // one here is unexpected — ignore.
                log::warn!("mux: inatteso packet VERSION fuori handshake");
            }
            MuxPacket::Tcp {
                header, payload, ..
            } => {
                log::debug!(
                    "mux RX TCP: sport={} dport={} flags={:02x} seq={} ack={} win={} payload={}",
                    header.sport,
                    header.dport,
                    header.flags,
                    header.seq,
                    header.ack,
                    header.window_bytes(),
                    payload.len()
                );
                self.dispatch_tcp(&header, &payload);
            }
            MuxPacket::Control { payload, .. } => {
                // Device notifications (e.g. "device restarted"). Not needed for M1.
                // Log the length only: payloads may carry device identifiers.
                log::debug!("mux RX CONTROL: {} byte", payload.len());
            }
            MuxPacket::Unknown { protocol, body, .. } => {
                // Ignore unknown protocols rather than tearing down the stream.
                log::debug!(
                    "mux RX protocollo sconosciuto {} ({protocol}, {} byte): {}",
                    proto_name(protocol),
                    body.len(),
                    hex_head(&body, 16)
                );
            }
        }
    }

    /// Handle an inbound TCP packet. Runs on the read thread.
    fn dispatch_tcp(&self, header: &TcpHeader, payload: &[u8]) {
        // Port inversion on ingress (usbmuxd `device_tcp_input`): the device puts
        // its own port in `th_sport` and ours in `th_dport`.
        let our_sport = header.dport;
        let device_port = header.sport;

        let conn = {
            let conns = self.connections.lock().unwrap_or_else(|e| e.into_inner());
            conns.get(&our_sport).cloned()
        };

        let Some(conn) = conn else {
            // No such connection: reply with an anonymous RST unless this already
            // is one (usbmuxd `send_anon_rst`).
            if !header.is_rst() {
                log::debug!(
                    "mux TCP in ingresso su sport sconosciuto {} (dport {}): RST anonimo",
                    header.dport,
                    header.sport
                );
                let _ = self.send_tcp(
                    our_sport,
                    device_port,
                    tcp_flags::RST,
                    0,
                    header.seq,
                    0,
                    &[],
                );
            }
            return;
        };

        // Update the device-advertised window and its ACK of our data. These can
        // unblock a writer parked on a full window.
        conn.tcp_rx_ack.store(header.ack, Ordering::Relaxed);
        conn.tcp_rx_win.store(header.window_bytes(), Ordering::Relaxed);
        if let Some(w) = conn.write_waker.lock().unwrap_or_else(|e| e.into_inner()).take() {
            w.wake();
        }

        let stage = *conn.stage.lock().unwrap_or_else(|e| e.into_inner());
        match stage {
            Stage::Connecting => {
                // Match SYN+ACK with masks, not exact equality: some firmware
                // adds PSH to the SYN-ACK.
                if header.is_syn() && header.is_ack() {
                    log::debug!(
                        "mux TCP SYN-ACK (sport {}): ISN={}, il nostro ACK atteso={}",
                        header.sport,
                        header.seq,
                        header.seq.wrapping_add(1)
                    );
                    // SYN-ACK. Our SYN consumed seq 0, so our data starts at 1 and
                    // the device's ACK field (== 1) acknowledges it. The device's
                    // ISN consumed its own seq 0, so the next byte we expect from
                    // it is ISN + 1.
                    let next_rx = header.seq.wrapping_add(1);
                    conn.tcp_tx_seq.store(1, Ordering::Relaxed);
                    conn.tcp_tx_ack.store(next_rx, Ordering::Relaxed);
                    conn.tcp_rx_ack.store(1, Ordering::Relaxed);
                    conn.tcp_next_rx.store(next_rx, Ordering::Relaxed);
                    // Send the final ACK of the three-way handshake.
                    let _ = self.send_tcp(
                        conn.sport,
                        conn.dport,
                        tcp_flags::ACK,
                        1,
                        next_rx,
                        OUR_TCP_WINDOW,
                        &[],
                    );
                    let mut s = conn.stage.lock().unwrap_or_else(|e| e.into_inner());
                    *s = Stage::Connected;
                    conn.stage_cv.notify_all();
                } else if header.is_rst() {
                    log::warn!(
                        "mux TCP RST in fase di connect (sport {}): porta chiusa?",
                        header.sport
                    );
                    let mut s = conn.stage.lock().unwrap_or_else(|e| e.into_inner());
                    *s = Stage::Refused;
                    conn.stage_cv.notify_all();
                } else {
                    log::debug!(
                        "mux TCP flags inattesi {:02x} in fase di connect (sport {}): ignorati",
                        header.flags,
                        header.sport
                    );
                }
                // Any other flags while connecting: ignore.
            }
            Stage::Connected => {
                if header.is_rst() || header.is_fin() {
                    log::warn!(
                        "mux TCP {} dal dispositivo (sport {}, seq {}, ack {}): connessione chiusa",
                        if header.is_rst() { "RST" } else { "FIN" },
                        header.sport,
                        header.seq,
                        header.ack
                    );
                    conn.teardown();
                    self.remove_connection(conn.sport);
                    return;
                }
                if !payload.is_empty() {
                    // Buffer for the async reader and wake it.
                    conn.push_inbound(payload.to_vec());
                    // Cumulative ACK: acknowledge everything received so far.
                    // USB bulk is reliable and in-order, so seq + len is the next
                    // expected byte.
                    let next_rx = header.seq.wrapping_add(payload.len() as u32);
                    conn.tcp_next_rx.store(next_rx, Ordering::Relaxed);
                    conn.tcp_tx_ack.store(next_rx, Ordering::Relaxed);
                    let _ = self.send_tcp(
                        conn.sport,
                        conn.dport,
                        tcp_flags::ACK,
                        conn.tcp_tx_seq.load(Ordering::Relaxed),
                        next_rx,
                        OUR_TCP_WINDOW,
                        &[],
                    );
                }
            }
            Stage::Refused | Stage::Closed => {
                // Already gone; drop the packet.
                log::debug!(
                    "mux TCP su connessione già chiusa (sport {}): packet scartato",
                    header.dport
                );
            }
        }
    }

    /// Mark the device dead and tear down every connection (wake readers and
    /// writers, unblock pending connects). Called by the read thread on exit.
    fn shutdown(&self) {
        log::debug!("mux: shutdown (alive -> false)");
        self.alive.store(false, Ordering::Release);
        let mut conns = self.connections.lock().unwrap_or_else(|e| e.into_inner());
        for conn in conns.values() {
            conn.teardown();
        }
        conns.clear();
    }
}

/// A userspace usbmux multiplexer for one iOS device.
///
/// Created by [`MuxDevice::open`] (which performs the handshake and starts the
/// read thread). Hand out streams with [`MuxDevice::connect`].
pub struct MuxDevice {
    inner: std::sync::Arc<DeviceInner>,
    rx_thread: Option<std::thread::JoinHandle<()>>,
}

impl std::fmt::Debug for MuxDevice {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MuxDevice")
            .field("framing", &self.inner.framing)
            .field("alive", &self.inner.alive.load(Ordering::Relaxed))
            .field(
                "connections",
                &self
                    .inner
                    .connections
                    .lock()
                    .map(|c| c.len())
                    .unwrap_or(0),
            )
            .finish()
    }
}

impl MuxDevice {
    /// Perform the usbmux handshake over `fd` and start the read thread.
    ///
    /// `fd` is the device file descriptor from Android's
    /// `UsbDeviceConnection.getFileDescriptor()` (owned by Kotlin — this struct
    /// must not outlive the connection). `endpoints` are the bulk IN/OUT
    /// addresses and `wMaxPacketSize` of the Apple usbmux interface.
    pub fn open(fd: RawFd, endpoints: UsbEndpoints) -> std::io::Result<MuxDevice> {
        let io = FdBulkIo::new(fd, endpoints);
        let mut parser = StreamParser::new(); // starts in V1 framing
        log::debug!(
            "mux handshake: epIn={:#04x} epOut={:#04x} maxPkt={}",
            endpoints.ep_in,
            endpoints.ep_out,
            endpoints.max_packet_size
        );

        // 1. VERSION request (v1 framing, no seq fields).
        io.write_out(&encode_version_request(), HANDSHAKE_TIMEOUT_MS)?;

        // 2. VERSION response (v1 framing). Loop over short reads until we have a
        //    complete Version packet.
        let mut buf = vec![0u8; USB_MTU];
        let version = loop {
            let n = io.read_in(&mut buf, HANDSHAKE_TIMEOUT_MS)?;
            if n == 0 {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "device closed the mux stream during handshake",
                ));
            }
            parser.push(&buf[..n]);
            if let Some(MuxPacket::Version(vh)) = parser
                .next_packet()
                .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?
            {
                break vh;
            }
            // else (other packet or need-more-bytes): loop.
        };
        log::debug!(
            "mux handshake: VERSION.major={} minor={}",
            version.major,
            version.minor
        );

        // 3. Negotiate framing. Modern iOS replies major == 2; send SETUP to switch
        //    the whole session to v2 framing. Older firmware (major < 2) stays v1.
        let (framing, mux_tx_seq, mux_rx_seq) = if version.major >= 2 {
            // SETUP resets mux seq: emit with tx_seq=0 / rx_seq=0xFFFF, then the
            // next packet uses tx_seq=1 (usbmuxd `send_packet`).
            io.write_out(&encode_setup(0, 0xFFFF), HANDSHAKE_TIMEOUT_MS)?;
            parser.set_framing(Framing::V2);
            (Framing::V2, 1u16, 0xFFFFu16)
        } else {
            (Framing::V1, 0u16, 0xFFFFu16)
        };
        log::debug!("mux handshake: framing negotiate -> {framing:?}");

        let inner = std::sync::Arc::new(DeviceInner {
            io,
            write_lock: Mutex::new(()),
            framing,
            mux_tx_seq: AtomicU16::new(mux_tx_seq),
            mux_rx_seq: AtomicU16::new(mux_rx_seq),
            connections: Mutex::new(HashMap::new()),
            next_sport: AtomicU16::new(1),
            alive: AtomicBool::new(true),
        });

        // 4. Start the read thread; it inherits the parser (and any buffered
        //    leftover bytes) so the stream stays contiguous.
        let inner_for_thread = std::sync::Arc::clone(&inner);
        let handle = std::thread::spawn(move || read_loop(inner_for_thread, parser));

        Ok(MuxDevice {
            inner,
            rx_thread: Some(handle),
        })
    }

    /// Open a TCP-in-mux connection to `dport` (e.g. `62078` for lockdown).
    ///
    /// Blocks (up to [`CONNECT_TIMEOUT`]) for the device's SYN-ACK. Returns a
    /// [`MuxConnection`](crate::conn::MuxConnection) implementing
    /// `AsyncRead + AsyncWrite`.
    pub fn connect(&self, dport: u16) -> std::io::Result<crate::conn::MuxConnection> {
        self.handle().connect(dport)
    }

    /// A lightweight, cloneable handle to this device (see [`MuxHandle`]).
    pub fn handle(&self) -> MuxHandle {
        MuxHandle {
            inner: std::sync::Arc::clone(&self.inner),
        }
    }

    /// Stop the read thread and tear down all connections. Idempotent.
    pub fn close(&mut self) {
        self.inner.shutdown();
        if let Some(h) = self.rx_thread.take() {
            // The thread wakes within READ_TIMEOUT_MS and observes `alive == false`.
            let _ = h.join();
        }
    }

    /// `true` while the read thread is running and the fd is presumed usable.
    pub fn is_alive(&self) -> bool {
        self.inner.alive.load(Ordering::Acquire)
    }
}

impl Drop for MuxDevice {
    fn drop(&mut self) {
        self.inner.shutdown();
        if let Some(h) = self.rx_thread.take() {
            let _ = h.join();
        }
    }
}

/// A lightweight, cloneable handle to a connected device.
///
/// Unlike [`MuxDevice`] (whose `Drop` shuts the whole mux down), dropping a
/// [`MuxHandle`] only drops its reference to the shared [`DeviceInner`]: the
/// device stays alive as long as the owning [`MuxDevice`] (or another handle)
/// exists. This lets long-lived flows (M4 sign + install, via the `idevice`
/// provider for AFC / installation_proxy) keep mux connections open without
/// the device lifetime being tied to them, and lets them be cloned into
/// `'static` futures.
pub struct MuxHandle {
    inner: std::sync::Arc<DeviceInner>,
}

impl Clone for MuxHandle {
    fn clone(&self) -> Self {
        Self {
            inner: std::sync::Arc::clone(&self.inner),
        }
    }
}

impl std::fmt::Debug for MuxHandle {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MuxHandle")
            .field("alive", &self.inner.alive.load(Ordering::Relaxed))
            .finish()
    }
}

/// Test-only constructor, available with the `test-util` feature.
#[cfg(feature = "test-util")]
impl MuxHandle {
    /// A handle to a device that is *not* connected (`alive == false`), with
    /// no real fd behind it. Any [`MuxHandle::connect`] on it fails immediately
    /// with `NotConnected` before touching the fd, so consumer code can test
    /// its error paths on the host without USB hardware.
    pub fn dead_for_test() -> Self {
        MuxHandle {
            inner: std::sync::Arc::new(DeviceInner {
                io: FdBulkIo::new(-1, UsbEndpoints::apple(0, 0)),
                write_lock: Mutex::new(()),
                framing: Framing::V2,
                mux_tx_seq: AtomicU16::new(1),
                mux_rx_seq: AtomicU16::new(0xFFFF),
                connections: Mutex::new(HashMap::new()),
                next_sport: AtomicU16::new(1),
                alive: AtomicBool::new(false),
            }),
        }
    }
}

impl MuxHandle {
    /// Open a TCP-in-mux connection to `dport` (e.g. `62078` for lockdown,
    /// `60106` for AFC, `60110` for installation_proxy).
    ///
    /// Blocks (up to [`CONNECT_TIMEOUT`]) for the device's SYN-ACK. Returns a
    /// [`MuxConnection`](crate::conn::MuxConnection) implementing
    /// `AsyncRead + AsyncWrite`.
    pub fn connect(&self, dport: u16) -> std::io::Result<crate::conn::MuxConnection> {
        if !self.inner.alive.load(Ordering::Acquire) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::NotConnected,
                "usbmux device is not connected",
            ));
        }

        let sport = self.inner.next_sport.fetch_add(1, Ordering::Relaxed);
        let conn = std::sync::Arc::new(ConnInner::new(sport, dport));
        self.inner
            .connections
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(sport, std::sync::Arc::clone(&conn));

        // Send SYN (seq 0, ack 0, our window).
        if let Err(e) = self.inner.send_tcp(
            sport,
            dport,
            tcp_flags::SYN,
            0,
            0,
            OUR_TCP_WINDOW,
            &[],
        ) {
            self.inner.remove_connection(sport);
            return Err(e);
        }

        // Wait for SYN-ACK / RST / teardown.
        log::debug!(
            "mux connect -> porta {dport}: SYN inviato (sport {sport}), attendo SYN-ACK"
        );
        let deadline = Instant::now() + CONNECT_TIMEOUT;
        let mut guard = conn.stage.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            match *guard {
                Stage::Connected => break,
                Stage::Refused => {
                    drop(guard);
                    conn.teardown();
                    self.inner.remove_connection(sport);
                    return Err(std::io::Error::new(
                        std::io::ErrorKind::ConnectionRefused,
                        "device refused the connection (port closed)",
                    ));
                }
                Stage::Closed => {
                    drop(guard);
                    self.inner.remove_connection(sport);
                    return Err(std::io::Error::new(
                        std::io::ErrorKind::ConnectionReset,
                        "connection closed before it was established",
                    ));
                }
                Stage::Connecting => {
                    let now = Instant::now();
                    if now >= deadline {
                        drop(guard);
                        conn.teardown();
                        self.inner.remove_connection(sport);
                        return Err(std::io::Error::new(
                            std::io::ErrorKind::TimedOut,
                            "timed out waiting for the device to accept the connection",
                        ));
                    }
                    guard = conn
                        .stage_cv
                        .wait_timeout(guard, deadline - now)
                        .unwrap_or_else(|e| e.into_inner())
                        .0;
                }
            }
        }
        drop(guard);

        Ok(crate::conn::MuxConnection::new(
            std::sync::Arc::clone(&self.inner),
            conn,
        ))
    }

    /// `true` while the read thread is running and the fd is presumed usable.
    pub fn is_alive(&self) -> bool {
        self.inner.alive.load(Ordering::Acquire)
    }
}

/// The background read loop. Owns the [`StreamParser`] and reads the bulk-IN
/// stream until the device dies or [`MuxDevice::close`] clears `alive`.
fn read_loop(inner: std::sync::Arc<DeviceInner>, mut parser: StreamParser) {
    let mut buf = vec![0u8; USB_MTU];
    let mut fatal = false;
    while inner.alive.load(Ordering::Acquire) {
        let n = match inner.io.read_in(&mut buf, READ_TIMEOUT_MS) {
            Ok(0) => continue, // no data, not an error; loop and re-check alive
            Ok(n) => n,
            Err(ref e) if e.kind() == std::io::ErrorKind::TimedOut => continue,
            Err(ref e) => {
                log::error!(
                    "mux: read_in fallito ({} / {e:?}): il dispositivo è andato via",
                    e.kind()
                );
                break; // ENODEV / EPIPE / ESHUTDOWN / …: device went away
            }
        };
        log::debug!("mux: read_in -> {n} byte");
        parser.push(&buf[..n]);
        loop {
            match parser.next_packet() {
                Ok(Some(pkt)) => inner.dispatch(pkt),
                Ok(None) => break, // need more bytes
                Err(e) => {
                    // Malformed stream: treat as fatal, tear down.
                    log::error!(
                        "mux: parse fallito ({e}): {} in coda, primi byte: {}",
                        parser.buffered(),
                        hex_head(parser.peek(32), 32)
                    );
                    fatal = true;
                    break;
                }
            }
        }
        if fatal {
            break;
        }
    }
    log::debug!("mux: read_loop terminato");
    inner.shutdown();
}

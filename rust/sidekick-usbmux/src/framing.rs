//! Pure wire-format encoding/decoding for the Apple usbmux protocol.
//!
//! No I/O, no Android dependencies: everything here is byte-buffer in / byte-buffer
//! out so it can be unit-tested on the host with fixtures.
//!
//! Wire facts verified against the usbmuxd C source (`src/device.c`, `src/usb.c`,
//! `src/usb.h`) and the standard Linux `struct tcphdr` (`<netinet/tcp.h>`); see
//! `docs/PROGRESS.md` (M1 research). All multi-byte fields are big-endian.
//!
//! # Framing
//!
//! - **v1 header (8 bytes)** — used only for the initial VERSION exchange:
//!   `protocol: u32`, `length: u32` (total packet length, header included).
//! - **v2 header (16 bytes)** — used after the SETUP negotiation:
//!   `protocol: u32`, `length: u32`, `magic: u32 (0xfeedface)`, `tx_seq: u16`,
//!   `rx_seq: u16`.
//!
//! v1 and v2 share their first 8 bytes, so a reader can always parse
//! `protocol`/`length` from offset 0 and only the payload offset (and the
//! presence of the seq fields) depends on the negotiated framing.
//!
//! # TCP-in-mux
//!
//! Each TCP packet carries a 20-byte `TcpHeader` (the standard Linux `tcphdr`
//! layout, big-endian) followed by an optional payload:
//!
//! ```text
//! off  size  field
//! 0    2     sport      (u16, host source port)
//! 2    2     dport      (u16, device port, e.g. 62078 for lockdown)
//! 4    4     seq        (u32, TCP sequence)
//! 8    4     ack        (u32, TCP acknowledgement)
//! 12   1     data-off   (0x50 == data offset 5 << 4)
//! 13   1     flags      (SYN=0x02, RST=0x04, PSH=0x08, ACK=0x10)
//! 14   2     win        (u16, receive window in 256-byte units == bytes >> 8)
//! 16   2     sum        (unused, 0)
//! 18   2     urp        (unused, 0)
//! ```
//!
//! Note the port inversion on ingress: a packet *from* the device carries the
//! device's port in `th_sport` and ours in `th_dport` (see usbmuxd
//! `device_tcp_input`: `sport = ntohs(th->th_dport); dport = ntohs(th->th_sport)`).

/// Maximum payload of a single USB bulk transfer the host issues for reads
/// (usbmuxd `USB_MRU`). A mux packet larger than this arrives split across
/// multiple reads and must be reassembled.
pub const USB_MRU: usize = 16384;

/// Maximum total size of one mux packet, header included (usbmuxd
/// `USB_MTU == 3 * 16384`).
pub const USB_MTU: usize = 3 * USB_MRU;

/// Apple usbmux bulk endpoint max packet size (usbmuxd `USB_PACKET_SIZE`).
pub const USB_PACKET_SIZE: u32 = 512;

/// `mux_header.magic` for v2 framing.
pub const MUX_MAGIC: u32 = 0xfeedface;

/// usbmux protocol numbers (`mux_protocol` enum).
pub mod proto {
    pub const VERSION: u32 = 0;
    pub const CONTROL: u32 = 1;
    pub const SETUP: u32 = 2;
    pub const RESULT: u32 = 5;
    pub const TCP: u32 = 6;
}

/// TCP flags used by the mux TCP layer (`<netinet/tcp.h>`).
pub mod tcp_flags {
    pub const FIN: u8 = 0x01;
    pub const SYN: u8 = 0x02;
    pub const RST: u8 = 0x04;
    pub const PSH: u8 = 0x08;
    pub const ACK: u8 = 0x10;
}

/// The data-offset nibble written into `TcpHeader` byte 12 (20 / 4 == 5, shifted
/// into the high nibble == 0x50). usbmuxd sets `th.th_off = sizeof(th) / 4`.
pub const TCP_DATA_OFFSET_BYTE: u8 = 0x50;

/// Size of the v1 mux header (protocol + length).
pub const V1_HEADER_LEN: usize = 8;

/// Size of the v2 mux header (protocol + length + magic + tx_seq + rx_seq).
pub const V2_HEADER_LEN: usize = 16;

/// Size of the version payload (`struct version_header`).
pub const VERSION_HEADER_LEN: usize = 12;

/// Size of the mux TCP header (`struct tcphdr`).
pub const TCP_HEADER_LEN: usize = 20;

/// Largest TCP payload that fits in one mux packet
/// (`USB_MTU - mux_header - tcphdr`), matching usbmuxd `max_payload`.
pub const MAX_TCP_PAYLOAD: usize = USB_MTU - V2_HEADER_LEN - TCP_HEADER_LEN;

// ---------------------------------------------------------------------------
// Encoding helpers
// ---------------------------------------------------------------------------

/// Build a v1-framed packet: `protocol` + `length` + `payload`.
///
/// `length` is the total packet size (8-byte header included), as the device
/// expects it.
pub fn encode_v1_packet(protocol: u32, payload: &[u8]) -> Vec<u8> {
    let total = (V1_HEADER_LEN + payload.len()) as u32;
    let mut out = Vec::with_capacity(total as usize);
    out.extend_from_slice(&protocol.to_be_bytes());
    out.extend_from_slice(&total.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

/// The version payload the host sends to request mux v2: `{major: 2, minor: 0,
/// padding: 0}` (usbmuxd `device_add`).
pub fn version_request_payload() -> [u8; VERSION_HEADER_LEN] {
    let mut p = [0u8; VERSION_HEADER_LEN];
    p[0..4].copy_from_slice(&2u32.to_be_bytes()); // major
    p[4..8].copy_from_slice(&0u32.to_be_bytes()); // minor
    p[8..12].copy_from_slice(&0u32.to_be_bytes()); // padding
    p
}

/// A decoded v1-framed packet header (protocol + total length).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct V1Header {
    pub protocol: u32,
    pub length: u32,
}

/// Parse a v1 header from the start of `buf` (needs >= 8 bytes).
pub fn parse_v1_header(buf: &[u8]) -> Option<V1Header> {
    if buf.len() < V1_HEADER_LEN {
        return None;
    }
    let protocol = u32::from_be_bytes(buf[0..4].try_into().ok()?);
    let length = u32::from_be_bytes(buf[4..8].try_into().ok()?);
    Some(V1Header { protocol, length })
}

/// A decoded version payload (`struct version_header`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VersionHeader {
    pub major: u32,
    pub minor: u32,
    pub padding: u32,
}

/// Parse a version payload located at `payload` (needs >= 12 bytes).
pub fn parse_version_header(payload: &[u8]) -> Option<VersionHeader> {
    if payload.len() < VERSION_HEADER_LEN {
        return None;
    }
    Some(VersionHeader {
        major: u32::from_be_bytes(payload[0..4].try_into().ok()?),
        minor: u32::from_be_bytes(payload[4..8].try_into().ok()?),
        padding: u32::from_be_bytes(payload[8..12].try_into().ok()?),
    })
}

/// A decoded v2 mux TCP header (the 20-byte `tcphdr`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TcpHeader {
    pub sport: u16,
    pub dport: u16,
    pub seq: u32,
    pub ack: u32,
    /// Byte 12 (data-offset nibble). Expected `0x50`; kept for fidelity.
    pub data_offset: u8,
    pub flags: u8,
    /// Receive window in 256-byte units (== window bytes >> 8).
    pub win: u16,
}

impl TcpHeader {
    /// Encode into a 20-byte big-endian buffer.
    pub fn encode(&self) -> [u8; TCP_HEADER_LEN] {
        let mut b = [0u8; TCP_HEADER_LEN];
        b[0..2].copy_from_slice(&self.sport.to_be_bytes());
        b[2..4].copy_from_slice(&self.dport.to_be_bytes());
        b[4..8].copy_from_slice(&self.seq.to_be_bytes());
        b[8..12].copy_from_slice(&self.ack.to_be_bytes());
        b[12] = self.data_offset;
        b[13] = self.flags;
        b[14..16].copy_from_slice(&self.win.to_be_bytes());
        // sum (16..18) and urp (18..20) stay zero.
        b
    }

    /// Decode a 20-byte `tcphdr` (needs >= 20 bytes).
    pub fn decode(buf: &[u8]) -> Option<TcpHeader> {
        if buf.len() < TCP_HEADER_LEN {
            return None;
        }
        Some(TcpHeader {
            sport: u16::from_be_bytes(buf[0..2].try_into().ok()?),
            dport: u16::from_be_bytes(buf[2..4].try_into().ok()?),
            seq: u32::from_be_bytes(buf[4..8].try_into().ok()?),
            ack: u32::from_be_bytes(buf[8..12].try_into().ok()?),
            data_offset: buf[12],
            flags: buf[13],
            win: u16::from_be_bytes(buf[14..16].try_into().ok()?),
        })
    }

    /// The receive window in bytes (the wire field is `bytes >> 8`).
    pub fn window_bytes(&self) -> u32 {
        (self.win as u32) << 8
    }

    pub fn is_syn(&self) -> bool {
        self.flags & tcp_flags::SYN != 0
    }
    pub fn is_ack(&self) -> bool {
        self.flags & tcp_flags::ACK != 0
    }
    pub fn is_rst(&self) -> bool {
        self.flags & tcp_flags::RST != 0
    }
    pub fn is_fin(&self) -> bool {
        self.flags & tcp_flags::FIN != 0
    }
}

/// Encode a v2-framed mux packet.
///
/// `protocol` is the mux protocol number; `body` is everything after the 16-byte
/// header (for TCP: the 20-byte `tcphdr` followed by the payload). `length` is
/// computed as the total packet size (header included).
pub fn encode_v2_packet(
    protocol: u32,
    tx_seq: u16,
    rx_seq: u16,
    body: &[u8],
) -> Vec<u8> {
    let total = (V2_HEADER_LEN + body.len()) as u32;
    let mut out = Vec::with_capacity(total as usize);
    out.extend_from_slice(&protocol.to_be_bytes());
    out.extend_from_slice(&total.to_be_bytes());
    out.extend_from_slice(&MUX_MAGIC.to_be_bytes());
    out.extend_from_slice(&tx_seq.to_be_bytes());
    out.extend_from_slice(&rx_seq.to_be_bytes());
    out.extend_from_slice(body);
    out
}

/// Build the SETUP packet body: a single byte `0x07` requesting mux v2
/// (usbmuxd sends `MUX_PROTO_SETUP` with a 1-byte payload `7`).
pub fn setup_payload() -> [u8; 1] {
    [0x07]
}

/// Build a complete VERSION request packet (v1 framing).
pub fn encode_version_request() -> Vec<u8> {
    encode_v1_packet(proto::VERSION, &version_request_payload())
}

/// Build a complete SETUP packet (v2 framing) with the given mux seq state.
///
/// Per usbmuxd, at SETUP the device resets `tx_seq = 0` and `rx_seq = 0xFFFF`;
/// the packet is emitted with those values and the caller then advances
/// `tx_seq` to 1.
pub fn encode_setup(tx_seq: u16, rx_seq: u16) -> Vec<u8> {
    encode_v2_packet(proto::SETUP, tx_seq, rx_seq, &setup_payload())
}

/// Build a complete TCP-in-mux packet body (tcphdr + payload) ready to be passed
/// to [`encode_v2_packet`].
pub fn encode_tcp_body(header: &TcpHeader, payload: &[u8]) -> Vec<u8> {
    let mut body = Vec::with_capacity(TCP_HEADER_LEN + payload.len());
    body.extend_from_slice(&header.encode());
    body.extend_from_slice(payload);
    body
}

// ---------------------------------------------------------------------------
// Stream parsing
// ---------------------------------------------------------------------------

/// A fully reassembled mux packet pulled off the [`StreamParser`].
///
/// `tx_seq`/`rx_seq` are only meaningful for v2-framed packets (after SETUP);
/// for v1-framed packets (the VERSION exchange) they are `None`. The device's
/// `rx_seq` is echoed back on every packet we send (see [`MuxDevice`]), so the
/// read path surfaces it here.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MuxPacket {
    /// VERSION response (only seen during the handshake, v1 framing).
    Version(VersionHeader),
    /// A TCP-in-mux packet. `header` is the decoded tcphdr, `payload` the rest.
    Tcp {
        header: TcpHeader,
        payload: Vec<u8>,
        tx_seq: Option<u16>,
        rx_seq: Option<u16>,
    },
    /// A CONTROL packet (device notifications); payload is the raw body.
    Control {
        payload: Vec<u8>,
        tx_seq: Option<u16>,
        rx_seq: Option<u16>,
    },
    /// An unrecognized protocol; carries the protocol number and raw body so the
    /// caller can log/ignore without losing bytes.
    Unknown {
        protocol: u32,
        body: Vec<u8>,
        tx_seq: Option<u16>,
        rx_seq: Option<u16>,
    },
}

/// Incremental parser for a stream of mux packets arriving over bulk IN.
///
/// Bulk IN is a byte stream with no message boundaries: a single read may return
/// a fraction of a packet, exactly one packet, or several packets plus partial
/// heads. The parser keeps an internal accumulator and yields one [`MuxPacket`]
/// at a time.
///
/// Framing mode: start in [`Framing::V1`]; once the host has sent SETUP, call
/// [`StreamParser::set_framing`](`Framing::V2`) so subsequent packets are decoded
/// with the 16-byte header (and the seq fields are surfaced for fidelity).
#[derive(Debug)]
pub struct StreamParser {
    buf: Vec<u8>,
    framing: Framing,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Framing {
    V1,
    V2,
}

impl StreamParser {
    pub fn new() -> Self {
        StreamParser {
            buf: Vec::new(),
            framing: Framing::V1,
        }
    }

    pub fn set_framing(&mut self, framing: Framing) {
        self.framing = framing;
    }

    pub fn framing(&self) -> Framing {
        self.framing
    }

    /// Append freshly read bytes.
    pub fn push(&mut self, data: &[u8]) {
        self.buf.extend_from_slice(data);
    }

    /// Number of buffered (unparsed) bytes.
    pub fn buffered(&self) -> usize {
        self.buf.len()
    }

    /// First `n` buffered bytes (diagnostic hex dumps on parse errors).
    pub fn peek(&self, n: usize) -> &[u8] {
        let n = n.min(self.buf.len());
        &self.buf[..n]
    }

    /// Try to parse and consume exactly one packet. Returns `None` if not enough
    /// bytes are buffered yet (call again after more [`push`](Self::push)).
    ///
    /// Returns `Err` on a malformed packet (bad length); the caller should treat
    /// that as a fatal stream error and tear the connection down.
    pub fn next_packet(&mut self) -> Result<Option<MuxPacket>, MalformedPacket> {
        // Need at least the 8-byte common prefix to read protocol + length.
        if self.buf.len() < V1_HEADER_LEN {
            return Ok(None);
        }
        let header = parse_v1_header(&self.buf).expect("length checked above");
        let length = header.length as usize;

        // Sanity bounds (usbmuxd rejects > USB_MRU per transfer and packets whose
        // declared length does not match). A mux packet is at most USB_MTU.
        if !(V1_HEADER_LEN..=USB_MTU).contains(&length) {
            return Err(MalformedPacket::BadLength(length));
        }
        if self.buf.len() < length {
            // Not a full packet yet; wait for more bytes.
            return Ok(None);
        }

        // Consume exactly `length` bytes.
        let packet: Vec<u8> = self.buf.drain(..length).collect();
        let header_size = match self.framing {
            Framing::V1 => V1_HEADER_LEN,
            Framing::V2 => V2_HEADER_LEN,
        };

        // The declared length must equal what we actually have for this packet.
        debug_assert_eq!(packet.len(), length);

        let protocol = header.protocol;
        let body = &packet[header_size.min(packet.len())..];

        // v2 packets carry tx_seq/rx_seq at bytes 12..16 of the mux header.
        let (tx_seq, rx_seq): (Option<u16>, Option<u16>) = match self.framing {
            Framing::V2 if packet.len() >= V2_HEADER_LEN => (
                Some(u16::from_be_bytes(packet[12..14].try_into().unwrap())),
                Some(u16::from_be_bytes(packet[14..16].try_into().unwrap())),
            ),
            _ => (None, None),
        };

        let parsed = match protocol {
            proto::VERSION => {
                let vh = parse_version_header(body)
                    .ok_or(MalformedPacket::ShortVersion)?;
                MuxPacket::Version(vh)
            }
            proto::TCP => {
                let th = TcpHeader::decode(body)
                    .ok_or(MalformedPacket::ShortTcp)?;
                MuxPacket::Tcp {
                    header: th,
                    payload: body[TCP_HEADER_LEN..].to_vec(),
                    tx_seq,
                    rx_seq,
                }
            }
            proto::CONTROL => MuxPacket::Control {
                payload: body.to_vec(),
                tx_seq,
                rx_seq,
            },
            other => MuxPacket::Unknown {
                protocol: other,
                body: body.to_vec(),
                tx_seq,
                rx_seq,
            },
        };
        Ok(Some(parsed))
    }
}

impl Default for StreamParser {
    fn default() -> Self {
        Self::new()
    }
}

/// Errors from [`StreamParser::next_packet`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MalformedPacket {
    /// Declared length is impossible (< 8 or > USB_MTU).
    BadLength(usize),
    /// VERSION packet too small to contain a version_header.
    ShortVersion,
    /// TCP packet too small to contain a tcphdr.
    ShortTcp,
}

impl std::fmt::Display for MalformedPacket {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            MalformedPacket::BadLength(n) => write!(f, "malformed mux packet: bad length {n}"),
            MalformedPacket::ShortVersion => write!(f, "malformed mux packet: short VERSION"),
            MalformedPacket::ShortTcp => write!(f, "malformed mux packet: short TCP"),
        }
    }
}

impl std::error::Error for MalformedPacket {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_request_is_exact_20_bytes() {
        // 8-byte v1 header + 12-byte version payload, major=2.
        let pkt = encode_version_request();
        assert_eq!(pkt.len(), 20);
        assert_eq!(u32::from_be_bytes(pkt[0..4].try_into().unwrap()), proto::VERSION);
        assert_eq!(u32::from_be_bytes(pkt[4..8].try_into().unwrap()), 20);
        assert_eq!(u32::from_be_bytes(pkt[8..12].try_into().unwrap()), 2); // major
        assert_eq!(u32::from_be_bytes(pkt[12..16].try_into().unwrap()), 0); // minor
        assert_eq!(u32::from_be_bytes(pkt[16..20].try_into().unwrap()), 0); // padding
    }

    #[test]
    fn setup_packet_is_exact_17_bytes_with_v2_header() {
        // 16-byte v2 header + 1-byte payload (0x07).
        let pkt = encode_setup(0, 0xFFFF);
        assert_eq!(pkt.len(), 17);
        assert_eq!(u32::from_be_bytes(pkt[0..4].try_into().unwrap()), proto::SETUP);
        assert_eq!(u32::from_be_bytes(pkt[4..8].try_into().unwrap()), 17);
        assert_eq!(u32::from_be_bytes(pkt[8..12].try_into().unwrap()), MUX_MAGIC);
        assert_eq!(u16::from_be_bytes(pkt[12..14].try_into().unwrap()), 0); // tx_seq
        assert_eq!(u16::from_be_bytes(pkt[14..16].try_into().unwrap()), 0xFFFF); // rx_seq
        assert_eq!(pkt[16], 0x07);
    }

    #[test]
    fn tcp_header_roundtrips_and_matches_linux_layout() {
        let h = TcpHeader {
            sport: 1234,
            dport: 62078,
            seq: 1,
            ack: 1,
            data_offset: TCP_DATA_OFFSET_BYTE,
            flags: tcp_flags::SYN,
            win: 512, // 131072 >> 8
        };
        let b = h.encode();
        assert_eq!(b.len(), 20);
        assert_eq!(b[12], 0x50);
        assert_eq!(b[13], 0x02);
        assert_eq!(TcpHeader::decode(&b).unwrap(), h);
        // window_bytes reverses the >>8 encoding.
        assert_eq!(h.window_bytes(), 131072);
    }

    #[test]
    fn syn_packet_on_the_wire() {
        // A SYN to lockdown (62078) with a 131072-byte window.
        let h = TcpHeader {
            sport: 1,
            dport: 62078,
            seq: 0,
            ack: 0,
            data_offset: TCP_DATA_OFFSET_BYTE,
            flags: tcp_flags::SYN,
            win: 512,
        };
        let body = encode_tcp_body(&h, &[]);
        let pkt = encode_v2_packet(proto::TCP, 0, 0xFFFF, &body);
        // 16 header + 20 tcphdr + 0 payload
        assert_eq!(pkt.len(), 36);
        assert_eq!(u32::from_be_bytes(pkt[4..8].try_into().unwrap()), 36);
        assert_eq!(pkt[8..12], MUX_MAGIC.to_be_bytes());
        // tcphdr starts at offset 16
        assert_eq!(u16::from_be_bytes(pkt[16..18].try_into().unwrap()), 1); // sport
        assert_eq!(u16::from_be_bytes(pkt[18..20].try_into().unwrap()), 62078); // dport
        assert_eq!(pkt[28], 0x50);
        assert_eq!(pkt[29], tcp_flags::SYN);
    }

    #[test]
    fn parse_single_v1_version_response() {
        // Device replies to VERSION with v1 framing: {2,0,0}.
        let mut p = StreamParser::new();
        let resp = encode_v1_packet(
            proto::VERSION,
            &{
                let mut v = [0u8; 12];
                v[0..4].copy_from_slice(&2u32.to_be_bytes());
                v
            },
        );
        p.push(&resp);
        match p.next_packet().unwrap().unwrap() {
            MuxPacket::Version(vh) => {
                assert_eq!(vh.major, 2);
                assert_eq!(vh.minor, 0);
            }
            other => panic!("expected Version, got {other:?}"),
        }
        assert_eq!(p.buffered(), 0);
    }

    #[test]
    fn parse_tcp_packet_with_payload_in_v2() {
        let mut p = StreamParser::new();
        p.set_framing(Framing::V2);
        let h = TcpHeader {
            sport: 5, // device's sport appears in th_dport on ingress
            dport: 7, // our sport appears in th_sport on ingress (inverted)
            seq: 42,
            ack: 7,
            data_offset: TCP_DATA_OFFSET_BYTE,
            flags: tcp_flags::ACK,
            win: 256,
        };
        let payload = b"hello lockdown";
        let body = encode_tcp_body(&h, payload);
        let pkt = encode_v2_packet(proto::TCP, 3, 0x1234, &body);
        p.push(&pkt);
        match p.next_packet().unwrap().unwrap() {
            MuxPacket::Tcp {
                header,
                payload,
                tx_seq,
                rx_seq,
            } => {
                assert_eq!(header.seq, 42);
                assert_eq!(header.ack, 7);
                assert_eq!(header.flags, tcp_flags::ACK);
                assert_eq!(payload, b"hello lockdown");
                // v2 seq fields are surfaced for the rx_seq echo.
                assert_eq!(tx_seq, Some(3));
                assert_eq!(rx_seq, Some(0x1234));
            }
            other => panic!("expected Tcp, got {other:?}"),
        }
    }

    #[test]
    fn reassembles_packet_split_across_reads() {
        // A large TCP packet (payload > USB_MRU is impossible, but a packet near
        // USB_MRU can arrive split). Feed it one byte at a time.
        let mut p = StreamParser::new();
        p.set_framing(Framing::V2);
        let h = TcpHeader {
            sport: 1,
            dport: 62078,
            seq: 1,
            ack: 1,
            data_offset: TCP_DATA_OFFSET_BYTE,
            flags: tcp_flags::ACK,
            win: 512,
        };
        let payload = vec![0xABu8; 1000];
        let body = encode_tcp_body(&h, &payload);
        let pkt = encode_v2_packet(proto::TCP, 0, 0, &body);

        for (i, byte) in pkt.iter().enumerate() {
            p.push(std::slice::from_ref(byte));
            let done = p.next_packet().unwrap();
            if i + 1 < pkt.len() {
                assert!(done.is_none(), "packet yielded too early at byte {i}");
            } else {
                match done.unwrap() {
                    MuxPacket::Tcp { payload, .. } => assert_eq!(payload, payload),
                    other => panic!("expected Tcp, got {other:?}"),
                }
            }
        }
    }

    #[test]
    fn parses_two_concatenated_packets() {
        let mut p = StreamParser::new();
        p.set_framing(Framing::V2);
        let h1 = TcpHeader {
            sport: 1,
            dport: 62078,
            seq: 1,
            ack: 1,
            data_offset: TCP_DATA_OFFSET_BYTE,
            flags: tcp_flags::ACK,
            win: 512,
        };
        let h2 = TcpHeader {
            sport: 2,
            dport: 62078,
            seq: 2,
            ack: 2,
            data_offset: TCP_DATA_OFFSET_BYTE,
            flags: tcp_flags::ACK,
            win: 512,
        };
        let mut stream = Vec::new();
        stream.extend(encode_v2_packet(proto::TCP, 0, 0, &encode_tcp_body(&h1, b"one")));
        stream.extend(encode_v2_packet(proto::TCP, 1, 0, &encode_tcp_body(&h2, b"two")));
        p.push(&stream);

        match p.next_packet().unwrap().unwrap() {
            MuxPacket::Tcp { payload, .. } => assert_eq!(payload, b"one"),
            other => panic!("expected Tcp, got {other:?}"),
        }
        match p.next_packet().unwrap().unwrap() {
            MuxPacket::Tcp { payload, .. } => assert_eq!(payload, b"two"),
            other => panic!("expected Tcp, got {other:?}"),
        }
        assert!(p.next_packet().unwrap().is_none());
    }

    #[test]
    fn rejects_bad_length() {
        let mut p = StreamParser::new();
        // length field = 5 (< V1_HEADER_LEN)
        let mut pkt = Vec::new();
        pkt.extend_from_slice(&proto::TCP.to_be_bytes());
        pkt.extend_from_slice(&5u32.to_be_bytes());
        p.push(&pkt);
        assert!(matches!(
            p.next_packet(),
            Err(MalformedPacket::BadLength(5))
        ));
    }

    #[test]
    fn rejects_oversized_length() {
        let mut p = StreamParser::new();
        let mut pkt = Vec::new();
        pkt.extend_from_slice(&proto::TCP.to_be_bytes());
        pkt.extend_from_slice(&((USB_MTU as u32) + 1).to_be_bytes());
        p.push(&pkt);
        assert!(matches!(
            p.next_packet(),
            Err(MalformedPacket::BadLength(_))
        ));
    }
}
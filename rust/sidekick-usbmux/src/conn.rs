//! [`MuxConnection`]: a single TCP-in-mux stream exposed as
//! `tokio::io::AsyncRead + AsyncWrite` — the shape `idevice::Idevice` consumes.
//!
//! Data path:
//! - **Inbound**: the device's read thread (see [`MuxDevice`]) queues payload
//!   chunks in [`ConnInner::inbound`] and wakes our `read_waker`. `poll_read`
//!   drains the queue into a local buffer.
//! - **Outbound**: `poll_write` checks the device-advertised receive window
//!   (`tcp_rx_win - unacked`), sends up to `MAX_TCP_PAYLOAD` bytes with a single
//!   blocking bulk-OUT ioctl under the device write lock, and advances the TCP
//!   sequence. If the window is full it parks the waker; the read thread wakes
//!   it when the device ACKs more data.
//!
//! Known M1 limitation (documented): `poll_write` performs a *blocking* ioctl on
//! the caller's thread. Lockdown exchanges are small and single-connection, so
//! this is fine for M1; large M4 uploads may want a dedicated writer thread.

use std::io;
use std::pin::Pin;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::task::{Context, Poll};

use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

use crate::device::{ConnInner, DeviceInner, OUR_TCP_WINDOW};
use crate::framing::{tcp_flags, MAX_TCP_PAYLOAD};

/// A TCP-in-mux stream. Implements `tokio::io::AsyncRead + AsyncWrite` (plus
/// `Unpin + Send + Sync + Debug`), satisfying `idevice::ReadWrite`.
pub struct MuxConnection {
    device: Arc<DeviceInner>,
    conn: Arc<ConnInner>,
    /// Local read buffer (one inbound chunk at a time).
    rbuf: Vec<u8>,
    rpos: usize,
    /// `true` once [`AsyncWrite::poll_shutdown`] has run.
    shutdown_done: bool,
}

impl std::fmt::Debug for MuxConnection {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MuxConnection")
            .field("sport", &self.conn.sport)
            .field("dport", &self.conn.dport)
            .field("closed", &self.conn.closed.load(Ordering::Relaxed))
            .finish()
    }
}

impl MuxConnection {
    pub(crate) fn new(device: Arc<DeviceInner>, conn: Arc<ConnInner>) -> Self {
        MuxConnection {
            device,
            conn,
            rbuf: Vec::new(),
            rpos: 0,
            shutdown_done: false,
        }
    }

    /// The device-side port this connection talks to (e.g. 62078 for lockdown).
    pub fn dport(&self) -> u16 {
        self.conn.dport
    }

    /// `true` once the connection has been torn down (locally or remotely).
    pub fn is_closed(&self) -> bool {
        self.conn.closed.load(Ordering::Acquire)
    }

    /// Bytes of unacknowledged data we have sent (window accounting).
    fn unacked(&self) -> u32 {
        self.conn
            .tcp_tx_seq
            .load(Ordering::Relaxed)
            .wrapping_sub(self.conn.tcp_rx_ack.load(Ordering::Relaxed))
    }

    /// Bytes the device is currently willing to accept.
    fn sendable(&self) -> usize {
        let win = self.conn.tcp_rx_win.load(Ordering::Relaxed);
        win.saturating_sub(self.unacked()) as usize
    }
}

impl AsyncRead for MuxConnection {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let this = &mut *self;
        loop {
            // Fast path: data still buffered from the last chunk.
            if this.rpos < this.rbuf.len() {
                let n = buf.remaining().min(this.rbuf.len() - this.rpos);
                buf.put_slice(&this.rbuf[this.rpos..this.rpos + n]);
                this.rpos += n;
                return Poll::Ready(Ok(()));
            }
            // Drain the next queued chunk, if any.
            let chunk = this
                .conn
                .inbound
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .pop_front();
            if let Some(chunk) = chunk {
                this.rbuf = chunk;
                this.rpos = 0;
                continue;
            }
            // Queue empty: EOF once torn down.
            if this.conn.closed.load(Ordering::Acquire) {
                return Poll::Ready(Ok(()));
            }
            // Park, then re-check to close the register/wake race.
            *this.conn.read_waker.lock().unwrap_or_else(|e| e.into_inner()) =
                Some(cx.waker().clone());
            let queue_nonempty = !this
                .conn
                .inbound
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .is_empty();
            if queue_nonempty || this.conn.closed.load(Ordering::Acquire) {
                continue;
            }
            return Poll::Pending;
        }
    }
}

impl AsyncWrite for MuxConnection {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        let this = &mut *self;
        if this.conn.closed.load(Ordering::Acquire) {
            return Poll::Ready(Err(io::Error::new(
                io::ErrorKind::ConnectionReset,
                "mux connection is closed",
            )));
        }
        if data.is_empty() {
            return Poll::Ready(Ok(0));
        }
        loop {
            let n = this.sendable().min(data.len()).min(MAX_TCP_PAYLOAD);
            if n > 0 {
                // Reserve the sequence range, then put it on the wire.
                // Flags: ACK only — usbmuxd `device_client_process` sends data with
                // plain `TH_ACK`, never PSH, and the device-side state machine is
                // strict about flags (usbmuxd itself tears a connection down on any
                // non-`TH_ACK` packet while connected).
                let seq = this.conn.tcp_tx_seq.fetch_add(n as u32, Ordering::Relaxed);
                let ack = this.conn.tcp_tx_ack.load(Ordering::Relaxed);
                return match this.device.send_tcp(
                    this.conn.sport,
                    this.conn.dport,
                    tcp_flags::ACK,
                    seq,
                    ack,
                    OUR_TCP_WINDOW,
                    &data[..n],
                ) {
                    Ok(()) => Poll::Ready(Ok(n)),
                    Err(e) => {
                        // Roll the reservation back so a retry re-sends the bytes.
                        this.conn.tcp_tx_seq.fetch_sub(n as u32, Ordering::Relaxed);
                        Poll::Ready(Err(e))
                    }
                };
            }
            // Window full: park, then re-check to close the register/wake race.
            *this.conn.write_waker.lock().unwrap_or_else(|e| e.into_inner()) =
                Some(cx.waker().clone());
            if this.conn.closed.load(Ordering::Acquire) {
                return Poll::Ready(Err(io::Error::new(
                    io::ErrorKind::ConnectionReset,
                    "mux connection closed while waiting for window",
                )));
            }
            if this.sendable() > 0 {
                continue;
            }
            return Poll::Pending;
        }
    }

    fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        // Every poll_write is a completed bulk transfer; nothing to flush.
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        let this = &mut *self;
        if !this.shutdown_done {
            this.shutdown_done = true;
            // Best-effort RST, then tear down locally (EOF readers, wake writers,
            // drop from the registry). usbmuxd `connection_teardown` only ever
            // sends RST on the wire — never FIN — so we mirror that.
            if !this.conn.closed.load(Ordering::Acquire) {
                let seq = this.conn.tcp_tx_seq.load(Ordering::Relaxed);
                let ack = this.conn.tcp_tx_ack.load(Ordering::Relaxed);
                let _ = this.device.send_tcp(
                    this.conn.sport,
                    this.conn.dport,
                    tcp_flags::RST,
                    seq,
                    ack,
                    OUR_TCP_WINDOW,
                    &[],
                );
            }
            this.conn.teardown();
            this.device.remove_connection(this.conn.sport);
        }
        Poll::Ready(Ok(()))
    }
}

impl Drop for MuxConnection {
    fn drop(&mut self) {
        // If the stream is dropped without an explicit shutdown, still tear the
        // connection down so the device stops queuing data for us.
        if !self.shutdown_done {
            self.conn.teardown();
            self.device.remove_connection(self.conn.sport);
        }
    }
}

// Compile-time proof that MuxConnection satisfies idevice's `ReadWrite` shape.
const _: fn() = || {
    fn assert_read_write<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send + Sync + std::fmt::Debug>() {}
    assert_read_write::<MuxConnection>();
};

//! Userspace Apple usbmux multiplexer.
//!
//! Speaks the usbmux wire protocol (v1/v2 framing, VERSION/SETUP handshake,
//! TCP-in-mux connections) directly over `USBDEVFS` ioctls on a file descriptor
//! obtained from Android's `UsbDeviceConnection`. No usbmuxd daemon involved.
//!
//! The protocol facts implemented here were verified against the usbmuxd C
//! source (host side, `src/device.c` + `src/usb.c`) and the Linux kernel's
//! `drivers/usb/core/devio.c`; see `docs/PROGRESS.md` (M1 research).
//!
//! # Layout
//!
//! - [`framing`] — pure wire encoding/decoding + a stream parser (host-testable).
//! - [`io`] — `USBDEVFS_BULK` ioctl wrapper over a device fd.
//! - [`device`] — [`MuxDevice`]: VERSION/SETUP handshake, background read loop,
//!   connection registry, `connect(port)`.
//! - [`conn`] — [`MuxConnection`]: a single TCP-in-mux stream implementing
//!   `tokio::io::AsyncRead + AsyncWrite` (what `idevice::Idevice` consumes).

pub mod conn;
pub mod device;
pub mod framing;
pub mod io;

pub use conn::MuxConnection;
pub use device::{MuxDevice, MuxHandle};
pub use framing::{Framing, StreamParser, MuxPacket};
pub use io::{FdBulkIo, UsbEndpoints};
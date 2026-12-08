//! IPA library (M3): parse an IPA's metadata/icon and rebuild an edited copy.
//!
//! An IPA is a ZIP with one `Payload/<Name>.app` bundle. This module only
//! reads/writes the archive and its `Info.plist`s; signing and provisioning
//! are M4. The original file is never modified: [`ipa_edit`] writes a new
//! archive at a caller-provided path.
//!
//! Icons: iOS stores PNGs "crushed" by pngcrush (a `CgBI` chunk, raw deflate
//! IDAT, BGRA pixels, premultiplied alpha) which Android cannot decode. The
//! largest available icon is converted to a standard PNG for the UI. Icons
//! compiled into `Assets.car` (modern asset catalogs) are not extractable
//! without an asset-catalog parser, so such apps simply have no preview icon.
//!
//! Edits applied here (M3): display name, bundle id (also rewritten in nested
//! extension/watch Info.plists), version, build, minimum iOS, icon file
//! replacement, removal of `PlugIns/`/`Extensions/`/`Watch/`, removal of
//! `UISupportedDevices`, file sharing. `get-task-allow` and extra
//! entitlements are validated here and applied at signing time (M4): they do
//! not belong in `Info.plist`.
//!
//! Every failure returns [`SidekickError::IpaError`]; the diagnostic detail
//! is logged (entry names/offsets only, never file contents).

use std::fs::{self, File};
use std::io::{Cursor, Read, Write};
use std::path::Path;

use flate2::read::DeflateDecoder;
use flate2::write::ZlibEncoder;
use flate2::Compression;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

use crate::errors::SidekickError;

const PNG_SIGNATURE: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
/// Bounds for a single entry we read into memory. Real Info.plists and
/// icons are far smaller; the limit stops a malformed archive from OOMing.
const MAX_ENTRY_BYTES: u64 = 32 * 1024 * 1024;
/// Sentinel carried out of [`build_edited`] when the app has no replaceable
/// PNG icon file (icon lives in `Assets.car`). Mapped to its own error
/// variant so the UI can explain it instead of a generic failure.
const ICON_UNSUPPORTED: &str = "icon replacement unsupported (no icon PNG)";

/// Metadata read from an IPA (declared in `sidekick.udl`; the scaffolding
/// generates the FFI conversion impls).
#[derive(Debug, Clone)]
pub struct IpaInfo {
    /// `CFBundleDisplayName`, else `CFBundleName`, else the `.app` name.
    pub display_name: String,
    /// `CFBundleIdentifier` (the app's original id).
    pub bundle_id: String,
    /// `CFBundleShortVersionString` (empty when missing).
    pub version: String,
    /// `CFBundleVersion` (empty when missing).
    pub build_number: String,
    /// `MinimumOSVersion` (empty when missing).
    pub min_ios_version: String,
    /// Size of the IPA file in bytes.
    pub size_bytes: u64,
    /// The largest bundled icon converted to a standard PNG, or empty when
    /// the app only has `Assets.car` icons / no icon.
    pub icon_png: Vec<u8>,
}

/// Requested edits for [`ipa_edit`].
#[derive(Debug, Clone)]
pub struct IpaEditSpec {
    /// New display name (must not be blank).
    pub display_name: String,
    /// Bundle id used when `auto_generate_bundle_id` is false.
    pub bundle_id: String,
    /// Derive the bundle id from the original id + a deterministic suffix of
    /// the team id instead of using `bundle_id`.
    pub auto_generate_bundle_id: bool,
    /// Signed-in team id; required only for auto-generation.
    pub team_id: String,
    /// New version; blank keeps the original.
    pub version: String,
    /// New build number; blank keeps the original.
    pub build_number: String,
    /// New minimum iOS version; blank keeps the original.
    pub min_ios_version: String,
    /// Drop `PlugIns/`, `Extensions/` and `Watch/`.
    pub remove_extensions: bool,
    /// Remove `UISupportedDevices`.
    pub remove_device_limit: bool,
    /// Set `UIFileSharingEnabled` + `LSSupportsOpeningDocumentsInPlace`.
    pub enable_file_sharing: bool,
    /// Signing-time entitlement (validated, applied in M4).
    pub force_debug_mode: bool,
    /// Extra entitlements as a plist/XML fragment (validated, applied in M4).
    pub extra_entitlements: String,
}

/// Reads the metadata and preview icon of an IPA.
pub fn ipa_parse(ipa_path: String) -> Result<IpaInfo, SidekickError> {
    match parse_ipa(Path::new(&ipa_path)) {
        Ok(info) => Ok(info),
        Err(e) => {
            log::warn!("ipa parse failed: {e}");
            Err(SidekickError::IpaError)
        }
    }
}

/// Rebuilds `original_ipa_path` with `spec` applied, writing the new archive
/// to `output_ipa_path` (caller-provided temporary path). `custom_icon_path`
/// is an optional standard PNG used to replace the app's icon files.
pub fn ipa_edit(
    original_ipa_path: String,
    output_ipa_path: String,
    custom_icon_path: String,
    spec: IpaEditSpec,
) -> Result<IpaInfo, SidekickError> {
    let icon_path = (!custom_icon_path.is_empty()).then(|| Path::new(&custom_icon_path));
    match build_edited(
        Path::new(&original_ipa_path),
        Path::new(&output_ipa_path),
        icon_path,
        &spec,
    ) {
        Ok(info) => Ok(info),
        Err(e) => {
            log::warn!("ipa edit failed: {e}");
            if e == ICON_UNSUPPORTED {
                Err(SidekickError::IpaIconUnsupported)
            } else {
                Err(SidekickError::IpaError)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Reading
// ---------------------------------------------------------------------------

fn parse_ipa(path: &Path) -> Result<IpaInfo, String> {
    let size_bytes = fs::metadata(path)
        .map_err(|e| format!("stat {}: {e}", path.display()))?
        .len();
    let file = File::open(path).map_err(|e| format!("open {}: {e}", path.display()))?;
    let mut archive = ZipArchive::new(file).map_err(|e| format!("zip: {e}"))?;
    let names = collect_names(&mut archive);
    let app_dir = main_app_dir(&names)?;
    let info_name = format!("{app_dir}Info.plist");
    let bytes = read_entry(&mut archive, &info_name)?;
    let dict = parse_plist_dictionary(&bytes)?;

    let app_name = app_dir
        .trim_start_matches("Payload/")
        .trim_end_matches('/')
        .trim_end_matches(".app")
        .to_string();
    let (display_name, bundle_id, version, build_number, min_ios_version) =
        plist_metadata(&dict, &app_name)?;
    let icon_png = extract_icon(&mut archive, &names, &app_dir, &dict).unwrap_or_default();

    Ok(IpaInfo {
        display_name,
        bundle_id,
        version,
        build_number,
        min_ios_version,
        size_bytes,
        icon_png,
    })
}

fn collect_names(archive: &mut ZipArchive<File>) -> Vec<String> {
    (0..archive.len())
        .filter_map(|i| archive.name_for_index(i).map(str::to_string))
        .collect()
}

/// Returns the single `Payload/<Name>.app/` directory of the archive.
fn main_app_dir(names: &[String]) -> Result<String, String> {
    let mut dirs: Vec<String> = names
        .iter()
        .filter(|name| name.starts_with("Payload/") && name.ends_with(".app/Info.plist"))
        .filter(|name| {
            name.strip_prefix("Payload/")
                .map(|rest| rest.matches('/').count() == 1)
                .unwrap_or(false)
        })
        .map(|name| name.trim_end_matches("Info.plist").to_string())
        .collect();
    dirs.sort();
    dirs.dedup();
    match dirs.len() {
        0 => Err("no Payload/<Name>.app/Info.plist in the archive".into()),
        1 => Ok(dirs.remove(0)),
        _ => Err(format!("multiple app bundles: {dirs:?}")),
    }
}

fn read_entry(archive: &mut ZipArchive<File>, name: &str) -> Result<Vec<u8>, String> {
    let mut entry = archive
        .by_name(name)
        .map_err(|e| format!("entry {name}: {e}"))?;
    if entry.size() > MAX_ENTRY_BYTES {
        return Err(format!("entry {name} is too large ({} bytes)", entry.size()));
    }
    let mut bytes = Vec::with_capacity(entry.size() as usize);
    entry
        .read_to_end(&mut bytes)
        .map_err(|e| format!("read {name}: {e}"))?;
    Ok(bytes)
}

fn parse_plist_dictionary(bytes: &[u8]) -> Result<plist::Dictionary, String> {
    match plist::Value::from_reader(Cursor::new(bytes)).map_err(|e| format!("plist: {e}"))? {
        plist::Value::Dictionary(dict) => Ok(dict),
        _ => Err("Info.plist root is not a dictionary".into()),
    }
}

fn is_binary_plist(bytes: &[u8]) -> bool {
    bytes.starts_with(b"bplist00")
}

fn serialize_plist(value: &plist::Value, binary: bool) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    if binary {
        plist::to_writer_binary(&mut out, value).map_err(|e| format!("plist write: {e}"))?;
    } else {
        plist::to_writer_xml(&mut out, value).map_err(|e| format!("plist write: {e}"))?;
    }
    Ok(out)
}

fn plist_string(dict: &plist::Dictionary, key: &str) -> Option<String> {
    dict.get(key)
        .and_then(plist::Value::as_string)
        .map(str::to_string)
}

fn plist_metadata(
    dict: &plist::Dictionary,
    fallback_name: &str,
) -> Result<(String, String, String, String, String), String> {
    let display_name = [
        plist_string(dict, "CFBundleDisplayName"),
        plist_string(dict, "CFBundleName"),
    ]
    .into_iter()
    .flatten()
    .find(|s| !s.trim().is_empty())
    .unwrap_or_else(|| fallback_name.to_string());

    let bundle_id = plist_string(dict, "CFBundleIdentifier")
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| "Info.plist has no CFBundleIdentifier".to_string())?;

    Ok((
        display_name.trim().to_string(),
        bundle_id.trim().to_string(),
        plist_string(dict, "CFBundleShortVersionString")
            .unwrap_or_default()
            .trim()
            .to_string(),
        plist_string(dict, "CFBundleVersion")
            .unwrap_or_default()
            .trim()
            .to_string(),
        plist_string(dict, "MinimumOSVersion")
            .unwrap_or_default()
            .trim()
            .to_string(),
    ))
}

// ---------------------------------------------------------------------------
// Icons
// ---------------------------------------------------------------------------

fn push_icon_base(out: &mut Vec<String>, raw: &str) {
    let base = raw.trim().trim_end_matches(".png").trim();
    if !base.is_empty() && !out.iter().any(|b| b.eq_ignore_ascii_case(base)) {
        out.push(base.to_string());
    }
}

/// Icon base names declared in the main Info.plist.
fn icon_bases(dict: &plist::Dictionary) -> Vec<String> {
    let mut bases = Vec::new();
    for key in ["CFBundleIcons", "CFBundleIcons~ipad"] {
        let Some(icons) = dict.get(key).and_then(plist::Value::as_dictionary) else {
            continue;
        };
        let Some(primary) = icons
            .get("CFBundlePrimaryIcon")
            .and_then(plist::Value::as_dictionary)
        else {
            continue;
        };
        let Some(files) = primary
            .get("CFBundleIconFiles")
            .and_then(plist::Value::as_array)
        else {
            continue;
        };
        for file in files {
            if let Some(s) = file.as_string() {
                push_icon_base(&mut bases, s);
            }
        }
    }
    if let Some(s) = plist_string(dict, "CFBundleIconFile") {
        push_icon_base(&mut bases, &s);
    }
    bases
}

/// Whether `filename` (at the `.app` root) is one of the icon files.
fn is_icon_file(filename: &str, bases: &[String]) -> bool {
    let lower = filename.to_ascii_lowercase();
    let Some(stem) = lower.strip_suffix(".png") else {
        return false;
    };
    if bases.is_empty() {
        return stem.contains("icon");
    }
    bases.iter().any(|base| {
        let base = base.to_ascii_lowercase();
        stem == base
            || stem.starts_with(&format!("{base}@"))
            || stem.starts_with(&format!("{base}~"))
    })
}

fn png_dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    if bytes.len() < 8 || &bytes[0..8] != PNG_SIGNATURE {
        return None;
    }
    // Scan for IHDR instead of assuming it is the first chunk: Apple CgBI
    // PNGs put a CgBI chunk before IHDR.
    let mut pos = 8usize;
    while pos + 8 <= bytes.len() {
        let len = u32::from_be_bytes(bytes[pos..pos + 4].try_into().ok()?) as usize;
        let kind = &bytes[pos + 4..pos + 8];
        let data_start = pos + 8;
        let data_end = data_start.checked_add(len)?;
        if data_end + 4 > bytes.len() {
            return None;
        }
        if kind == b"IHDR" {
            if len < 13 {
                return None;
            }
            let data = &bytes[data_start..data_end];
            let width = u32::from_be_bytes(data[0..4].try_into().ok()?);
            let height = u32::from_be_bytes(data[4..8].try_into().ok()?);
            return (width > 0 && height > 0).then_some((width, height));
        }
        pos = data_end + 4;
    }
    None
}

fn has_chunk(bytes: &[u8], kind: &[u8; 4]) -> bool {
    let mut pos = 8usize;
    while pos + 8 <= bytes.len() {
        let len = u32::from_be_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
        let chunk_kind = &bytes[pos + 4..pos + 8];
        if chunk_kind == kind {
            return true;
        }
        let Some(next) = (pos + 8)
            .checked_add(len)
            .and_then(|end| end.checked_add(4))
        else {
            return false;
        };
        if next > bytes.len() {
            return false;
        }
        pos = next;
    }
    false
}

/// Picks the largest icon declared at the `.app` root and returns it as a
/// standard PNG (converting CgBI-crushed icons). `None` when no usable icon
/// exists.
fn extract_icon(
    archive: &mut ZipArchive<File>,
    names: &[String],
    app_dir: &str,
    dict: &plist::Dictionary,
) -> Option<Vec<u8>> {
    let bases = icon_bases(dict);
    let mut candidates: Vec<(u64, String, Vec<u8>)> = Vec::new();
    for name in names {
        let Some(rest) = name.strip_prefix(app_dir) else {
            continue;
        };
        if rest.contains('/') || !is_icon_file(rest, &bases) {
            continue;
        }
        let bytes = match read_entry(archive, name) {
            Ok(bytes) => bytes,
            Err(e) => {
                log::warn!("ipa icon {rest} skipped: {e}");
                continue;
            }
        };
        let Some((w, h)) = png_dimensions(&bytes) else {
            log::warn!("ipa icon {rest} skipped: not a valid PNG header");
            continue;
        };
        candidates.push((w as u64 * h as u64, rest.to_string(), bytes));
    }
    candidates.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    for (_, name, bytes) in candidates {
        match normalize_icon(&bytes) {
            Ok(png) => return Some(png),
            Err(e) => log::warn!("ipa icon {name} not decodable: {e}"),
        }
    }
    None
}

/// Returns a standard PNG for `bytes`, converting Apple's CgBI format.
fn normalize_icon(bytes: &[u8]) -> Result<Vec<u8>, String> {
    if png_dimensions(bytes).is_none() {
        return Err("invalid PNG header".into());
    }
    if !has_chunk(bytes, b"CgBI") {
        return Ok(bytes.to_vec());
    }
    let (width, height, rgba) = decode_cgbi_png(bytes)?;
    encode_rgba_png(width, height, &rgba)
}

/// Decodes an Apple CgBI PNG into standard RGBA8 pixels.
fn decode_cgbi_png(bytes: &[u8]) -> Result<(u32, u32, Vec<u8>), String> {
    if !bytes.starts_with(PNG_SIGNATURE) {
        return Err("invalid PNG signature".into());
    }
    let mut pos = 8usize;
    let mut ihdr: Option<&[u8]> = None;
    let mut idat = Vec::new();
    let mut saw_cgbi = false;
    while pos + 8 <= bytes.len() {
        let len = u32::from_be_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
        let kind = &bytes[pos + 4..pos + 8];
        let data_start = pos + 8;
        let data_end = data_start
            .checked_add(len)
            .ok_or_else(|| "chunk length overflow".to_string())?;
        if data_end + 4 > bytes.len() {
            return Err("truncated PNG chunk".into());
        }
        let data = &bytes[data_start..data_end];
        match kind {
            b"IHDR" => ihdr = Some(data),
            b"CgBI" => saw_cgbi = true,
            b"IDAT" => idat.extend_from_slice(data),
            b"IEND" => break,
            _ => {}
        }
        pos = data_end + 4;
    }
    if !saw_cgbi {
        return Err("not a CgBI PNG".into());
    }
    let ihdr = ihdr.ok_or_else(|| "missing IHDR".to_string())?;
    if ihdr.len() < 13 {
        return Err("truncated IHDR".into());
    }
    let width = u32::from_be_bytes(ihdr[0..4].try_into().unwrap());
    let height = u32::from_be_bytes(ihdr[4..8].try_into().unwrap());
    let (bit_depth, color_type, compression, filter, interlace) =
        (ihdr[8], ihdr[9], ihdr[10], ihdr[11], ihdr[12]);
    if width == 0 || height == 0 {
        return Err("empty PNG".into());
    }
    // Apple's pngcrush output is 8-bit non-interlaced RGBA/RGB.
    if bit_depth != 8 || compression != 0 || filter != 0 || interlace != 0 {
        return Err(format!(
            "unsupported CgBI layout (depth {bit_depth}, interlace {interlace})"
        ));
    }
    let bpp = match color_type {
        6 => 4,
        2 => 3,
        other => return Err(format!("unsupported CgBI color type {other}")),
    };

    let mut raw = Vec::new();
    DeflateDecoder::new(&idat[..])
        .read_to_end(&mut raw)
        .map_err(|e| format!("CgBI inflate: {e}"))?;

    let row_len = width as usize * bpp;
    let expected = height as usize * (row_len + 1);
    if raw.len() != expected {
        return Err(format!(
            "CgBI payload is {} bytes, expected {expected}",
            raw.len()
        ));
    }

    let mut pixels = vec![0u8; height as usize * row_len];
    let mut previous = vec![0u8; row_len];
    for y in 0..height as usize {
        let src = y * (row_len + 1);
        let filter_type = raw[src];
        let mut current = vec![0u8; row_len];
        for x in 0..row_len {
            let value = raw[src + 1 + x];
            let left = if x >= bpp { current[x - bpp] } else { 0 };
            let up = previous[x];
            let up_left = if x >= bpp { previous[x - bpp] } else { 0 };
            current[x] = match filter_type {
                0 => value,
                1 => value.wrapping_add(left),
                2 => value.wrapping_add(up),
                3 => value.wrapping_add(((left as u16 + up as u16) / 2) as u8),
                4 => value.wrapping_add(paeth(left, up, up_left)),
                other => return Err(format!("unknown PNG filter {other}")),
            };
        }
        pixels[y * row_len..(y + 1) * row_len].copy_from_slice(&current);
        previous = current;
    }

    // CgBI stores BGRA with premultiplied alpha.
    let pixel_count = width as usize * height as usize;
    let mut rgba = vec![0u8; pixel_count * 4];
    for i in 0..pixel_count {
        if bpp == 4 {
            let b = pixels[i * 4];
            let g = pixels[i * 4 + 1];
            let r = pixels[i * 4 + 2];
            let a = pixels[i * 4 + 3];
            rgba[i * 4] = unpremultiply(r, a);
            rgba[i * 4 + 1] = unpremultiply(g, a);
            rgba[i * 4 + 2] = unpremultiply(b, a);
            rgba[i * 4 + 3] = a;
        } else {
            rgba[i * 4] = pixels[i * 3 + 2];
            rgba[i * 4 + 1] = pixels[i * 3 + 1];
            rgba[i * 4 + 2] = pixels[i * 3];
            rgba[i * 4 + 3] = 255;
        }
    }
    Ok((width, height, rgba))
}

fn paeth(left: u8, up: u8, up_left: u8) -> u8 {
    let p = left as i16 + up as i16 - up_left as i16;
    let pa = (p - left as i16).abs();
    let pb = (p - up as i16).abs();
    let pc = (p - up_left as i16).abs();
    if pa <= pb && pa <= pc {
        left
    } else if pb <= pc {
        up
    } else {
        up_left
    }
}

fn unpremultiply(channel: u8, alpha: u8) -> u8 {
    if alpha == 0 {
        0
    } else {
        ((channel as u32 * 255 + alpha as u32 / 2) / alpha as u32).min(255) as u8
    }
}

/// Encodes RGBA8 pixels as a standard (non-interlaced, filter 0) PNG.
fn encode_rgba_png(width: u32, height: u32, rgba: &[u8]) -> Result<Vec<u8>, String> {
    let row_len = width as usize * 4;
    if rgba.len() != row_len * height as usize {
        return Err("RGBA buffer size mismatch".into());
    }
    let mut raw = Vec::with_capacity(height as usize * (row_len + 1));
    for y in 0..height as usize {
        raw.push(0); // filter: none
        raw.extend_from_slice(&rgba[y * row_len..(y + 1) * row_len]);
    }
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
    encoder
        .write_all(&raw)
        .map_err(|e| format!("zlib: {e}"))?;
    let compressed = encoder.finish().map_err(|e| format!("zlib: {e}"))?;

    let mut out = Vec::with_capacity(compressed.len() + 64);
    out.extend_from_slice(PNG_SIGNATURE);
    let mut ihdr = Vec::with_capacity(13);
    ihdr.extend_from_slice(&width.to_be_bytes());
    ihdr.extend_from_slice(&height.to_be_bytes());
    ihdr.extend_from_slice(&[8, 6, 0, 0, 0]);
    write_png_chunk(&mut out, b"IHDR", &ihdr);
    write_png_chunk(&mut out, b"IDAT", &compressed);
    write_png_chunk(&mut out, b"IEND", &[]);
    Ok(out)
}

fn write_png_chunk(out: &mut Vec<u8>, kind: &[u8; 4], data: &[u8]) {
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    out.extend_from_slice(kind);
    out.extend_from_slice(data);
    let mut crc = crc32fast::Hasher::new();
    crc.update(kind);
    crc.update(data);
    out.extend_from_slice(&crc.finalize().to_be_bytes());
}

// ---------------------------------------------------------------------------
// Editing
// ---------------------------------------------------------------------------

fn build_edited(
    original: &Path,
    output: &Path,
    custom_icon: Option<&Path>,
    spec: &IpaEditSpec,
) -> Result<IpaInfo, String> {
    if original == output {
        return Err("output path must differ from the original IPA".into());
    }
    let display_name = spec.display_name.trim();
    if display_name.is_empty() {
        return Err("display name is blank".into());
    }
    validate_entitlements(&spec.extra_entitlements)?;

    let source = File::open(original).map_err(|e| format!("open {}: {e}", original.display()))?;
    let mut archive = ZipArchive::new(source).map_err(|e| format!("zip: {e}"))?;
    let names = collect_names(&mut archive);
    let app_dir = main_app_dir(&names)?;
    let info_name = format!("{app_dir}Info.plist");
    let info_bytes = read_entry(&mut archive, &info_name)?;
    let info_is_binary = is_binary_plist(&info_bytes);
    let mut info = parse_plist_dictionary(&info_bytes)?;

    let app_name = app_dir
        .trim_start_matches("Payload/")
        .trim_end_matches('/')
        .trim_end_matches(".app")
        .to_string();
    let (_, original_bundle, original_version, original_build, original_min) =
        plist_metadata(&info, &app_name)?;

    let new_bundle = if spec.auto_generate_bundle_id {
        let team = spec.team_id.trim();
        if team.is_empty() {
            return Err("auto bundle id requires a signed-in team id".into());
        }
        generate_bundle_id(&original_bundle, team)?
    } else {
        spec.bundle_id.trim().to_string()
    };
    validate_bundle_id(&new_bundle)?;

    let version = non_empty_or(spec.version.trim(), &original_version);
    let build = non_empty_or(spec.build_number.trim(), &original_build);
    let min_ios = non_empty_or(spec.min_ios_version.trim(), &original_min);

    info.insert(
        "CFBundleDisplayName".to_string(),
        plist::Value::String(display_name.to_string()),
    );
    info.insert(
        "CFBundleIdentifier".to_string(),
        plist::Value::String(new_bundle.clone()),
    );
    if !version.is_empty() {
        info.insert(
            "CFBundleShortVersionString".to_string(),
            plist::Value::String(version.clone()),
        );
    }
    if !build.is_empty() {
        info.insert(
            "CFBundleVersion".to_string(),
            plist::Value::String(build.clone()),
        );
    }
    if !min_ios.is_empty() {
        info.insert(
            "MinimumOSVersion".to_string(),
            plist::Value::String(min_ios.clone()),
        );
    }
    if spec.remove_device_limit {
        info.remove("UISupportedDevices");
    }
    if spec.enable_file_sharing {
        info.insert(
            "UIFileSharingEnabled".to_string(),
            plist::Value::Boolean(true),
        );
        info.insert(
            "LSSupportsOpeningDocumentsInPlace".to_string(),
            plist::Value::Boolean(true),
        );
    }

    let icon_bases = icon_bases(&info);
    let custom_icon_bytes = match custom_icon {
        Some(path) => {
            let bytes = fs::read(path).map_err(|e| format!("read icon {}: {e}", path.display()))?;
            if png_dimensions(&bytes).is_none() {
                return Err("custom icon is not a PNG".into());
            }
            Some(bytes)
        }
        None => None,
    };
    let preview_icon = custom_icon_bytes.clone().unwrap_or_else(|| {
        extract_icon(&mut archive, &names, &app_dir, &info).unwrap_or_default()
    });

    // Refuse to claim an icon replacement that would write nothing: apps
    // whose icon is only in Assets.car have no PNG entry to replace.
    if custom_icon_bytes.is_some() && !has_replaceable_icon(&names, &app_dir, &icon_bases) {
        return Err(ICON_UNSUPPORTED.to_string());
    }

    let edited_info = serialize_plist(&plist::Value::Dictionary(info), info_is_binary)?;
    let rewrite_nested = !spec.remove_extensions && original_bundle != new_bundle;

    let destination =
        File::create(output).map_err(|e| format!("create {}: {e}", output.display()))?;
    let mut writer = ZipWriter::new(destination);
    let deflated = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);

    for index in 0..archive.len() {
        let name = archive
            .name_for_index(index)
            .ok_or_else(|| format!("entry {index} has no name"))?
            .to_string();

        if spec.remove_extensions && is_removed_entry(&name, &app_dir) {
            continue;
        }
        if name == info_name {
            writer
                .start_file(&name, deflated)
                .map_err(|e| format!("write {name}: {e}"))?;
            writer
                .write_all(&edited_info)
                .map_err(|e| format!("write {name}: {e}"))?;
            continue;
        }
        if let Some(icon) = &custom_icon_bytes {
            let icon_entry = name
                .strip_prefix(&app_dir)
                .map(|rest| is_app_root_file(&name, &app_dir) && is_icon_file(rest, &icon_bases))
                .unwrap_or(false);
            if icon_entry {
                writer
                    .start_file(&name, deflated)
                    .map_err(|e| format!("write {name}: {e}"))?;
                writer
                    .write_all(icon)
                    .map_err(|e| format!("write {name}: {e}"))?;
                continue;
            }
        }
        if rewrite_nested && is_nested_info_plist(&name, &app_dir) {
            let bytes = read_entry(&mut archive, &name)?;
            let binary = is_binary_plist(&bytes);
            let mut value =
                plist::Value::from_reader(Cursor::new(&bytes))
                    .map_err(|e| format!("nested plist {name}: {e}"))?;
            rewrite_bundle_ids(&mut value, &original_bundle, &new_bundle);
            let bytes = serialize_plist(&value, binary)?;
            writer
                .start_file(&name, deflated)
                .map_err(|e| format!("write {name}: {e}"))?;
            writer
                .write_all(&bytes)
                .map_err(|e| format!("write {name}: {e}"))?;
            continue;
        }

        let file = archive
            .by_index(index)
            .map_err(|e| format!("copy {name}: {e}"))?;
        writer
            .raw_copy_file(file)
            .map_err(|e| format!("copy {name}: {e}"))?;
    }
    let file = writer.finish().map_err(|e| format!("zip finalize: {e}"))?;
    file.sync_all().map_err(|e| format!("sync: {e}"))?;
    drop(file);

    let size_bytes = fs::metadata(output)
        .map_err(|e| format!("stat {}: {e}", output.display()))?
        .len();
    Ok(IpaInfo {
        display_name: display_name.to_string(),
        bundle_id: new_bundle,
        version,
        build_number: build,
        min_ios_version: min_ios,
        size_bytes,
        icon_png: preview_icon,
    })
}

fn non_empty_or(value: &str, fallback: &str) -> String {
    if value.is_empty() {
        fallback.to_string()
    } else {
        value.to_string()
    }
}

/// Deterministic per-team suffix: first five alphanumerics of the team id.
/// Re-editing with the same account always produces the same bundle id.
fn generate_bundle_id(original: &str, team_id: &str) -> Result<String, String> {
    let suffix: String = team_id
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(5)
        .collect();
    if suffix.is_empty() {
        return Err("team id has no usable characters".into());
    }
    Ok(format!("{original}.{suffix}"))
}

fn validate_bundle_id(bundle_id: &str) -> Result<(), String> {
    if bundle_id.is_empty() || bundle_id.len() > 200 {
        return Err("bundle id length is invalid".into());
    }
    if bundle_id.starts_with('.') || bundle_id.ends_with('.') || bundle_id.contains("..") {
        return Err("bundle id has empty components".into());
    }
    if !bundle_id
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-')
    {
        return Err("bundle id has invalid characters".into());
    }
    Ok(())
}

/// Validates the extra-entitlements field without applying it: a plist/XML
/// dictionary fragment (as the UI hint suggests) or a complete plist.
fn validate_entitlements(raw: &str) -> Result<(), String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(());
    }
    let xml = if trimmed.starts_with("<?xml") || trimmed.starts_with("<plist") {
        trimmed.to_string()
    } else if trimmed.starts_with("<dict") {
        format!("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<plist version=\"1.0\">{trimmed}</plist>")
    } else {
        format!(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<plist version=\"1.0\"><dict>{trimmed}</dict></plist>"
        )
    };
    let value = plist::Value::from_reader(Cursor::new(xml.into_bytes()))
        .map_err(|e| format!("entitlements plist: {e}"))?;
    if !matches!(value, plist::Value::Dictionary(_)) {
        return Err("entitlements must be a dictionary".into());
    }
    Ok(())
}

fn is_removed_entry(name: &str, app_dir: &str) -> bool {
    let Some(rest) = name.strip_prefix(app_dir) else {
        return false;
    };
    ["PlugIns/", "Extensions/", "Watch/"]
        .iter()
        .any(|prefix| rest.starts_with(prefix))
}

fn is_app_root_file(name: &str, app_dir: &str) -> bool {
    name.strip_prefix(app_dir)
        .map(|rest| !rest.is_empty() && !rest.contains('/'))
        .unwrap_or(false)
}

fn has_replaceable_icon(names: &[String], app_dir: &str, bases: &[String]) -> bool {
    names.iter().any(|name| {
        name.strip_prefix(app_dir)
            .map(|rest| is_app_root_file(name, app_dir) && is_icon_file(rest, bases))
            .unwrap_or(false)
    })
}

fn is_nested_info_plist(name: &str, app_dir: &str) -> bool {
    let Some(rest) = name.strip_prefix(app_dir) else {
        return false;
    };
    rest.contains('/') && rest.ends_with("/Info.plist")
}

/// Rewrites the app's bundle id inside nested Info.plists (extensions,
/// watch apps) so they keep the required main-id prefix.
fn rewrite_bundle_ids(value: &mut plist::Value, old: &str, new: &str) {
    match value {
        plist::Value::Dictionary(dict) => {
            for (key, child) in dict.iter_mut() {
                if matches!(
                    key.as_str(),
                    "CFBundleIdentifier"
                        | "WKCompanionAppBundleIdentifier"
                        | "WKAppBundleIdentifier"
                ) {
                    if let plist::Value::String(s) = child {
                        *s = rewrite_prefix(s, old, new);
                    }
                }
                rewrite_bundle_ids(child, old, new);
            }
        }
        plist::Value::Array(items) => {
            for item in items {
                rewrite_bundle_ids(item, old, new);
            }
        }
        _ => {}
    }
}

fn rewrite_prefix(value: &str, old: &str, new: &str) -> String {
    if value == old {
        return new.to_string();
    }
    match value.strip_prefix(old) {
        Some(rest) if rest.starts_with('.') => format!("{new}{rest}"),
        _ => value.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!("sidekick-ipa-{}", uuid::Uuid::new_v4()));
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }

        fn join(&self, name: &str) -> PathBuf {
            self.0.join(name)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn rgba_png(width: u32, height: u32, pixel: [u8; 4]) -> Vec<u8> {
        let mut pixels = Vec::with_capacity(width as usize * height as usize * 4);
        for _ in 0..width as usize * height as usize {
            pixels.extend_from_slice(&pixel);
        }
        encode_rgba_png(width, height, &pixels).unwrap()
    }

    fn cgbi_png(width: u32, height: u32, bgra: &[[u8; 4]]) -> Vec<u8> {
        let mut raw = Vec::with_capacity(height as usize * (1 + width as usize * 4));
        for y in 0..height as usize {
            raw.push(0);
            for x in 0..width as usize {
                raw.extend_from_slice(&bgra[y * width as usize + x]);
            }
        }
        let mut encoder = flate2::write::DeflateEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(&raw).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut out = Vec::new();
        out.extend_from_slice(PNG_SIGNATURE);
        write_png_chunk(&mut out, b"CgBI", &[0x50, 0x00, 0x20, 0x06]);
        let mut ihdr = Vec::new();
        ihdr.extend_from_slice(&width.to_be_bytes());
        ihdr.extend_from_slice(&height.to_be_bytes());
        ihdr.extend_from_slice(&[8, 6, 0, 0, 0]);
        write_png_chunk(&mut out, b"IHDR", &ihdr);
        write_png_chunk(&mut out, b"IDAT", &compressed);
        write_png_chunk(&mut out, b"IEND", &[]);
        out
    }

    fn main_plist(bundle_id: &str) -> plist::Dictionary {
        let mut icons = plist::Dictionary::new();
        let mut primary = plist::Dictionary::new();
        primary.insert(
            "CFBundleIconFiles".to_string(),
            plist::Value::Array(vec![plist::Value::String("AppIcon60x60".to_string())]),
        );
        icons.insert(
            "CFBundlePrimaryIcon".to_string(),
            plist::Value::Dictionary(primary),
        );

        let mut dict = plist::Dictionary::new();
        dict.insert(
            "CFBundleDisplayName".to_string(),
            plist::Value::String("Original App".to_string()),
        );
        dict.insert(
            "CFBundleName".to_string(),
            plist::Value::String("Original".to_string()),
        );
        dict.insert(
            "CFBundleIdentifier".to_string(),
            plist::Value::String(bundle_id.to_string()),
        );
        dict.insert(
            "CFBundleShortVersionString".to_string(),
            plist::Value::String("1.0".to_string()),
        );
        dict.insert(
            "CFBundleVersion".to_string(),
            plist::Value::String("1".to_string()),
        );
        dict.insert(
            "MinimumOSVersion".to_string(),
            plist::Value::String("15.0".to_string()),
        );
        dict.insert(
            "UISupportedDevices".to_string(),
            plist::Value::Array(vec![plist::Value::String("iPhone14,2".to_string())]),
        );
        dict.insert("CFBundleIcons".to_string(), plist::Value::Dictionary(icons));
        dict
    }

    fn write_ipa(path: &Path, bundle_id: &str) {
        write_ipa_with_icon(path, bundle_id, rgba_png(120, 120, [10, 20, 30, 255]));
    }

    fn write_ipa_with_icon(path: &Path, bundle_id: &str, icon: Vec<u8>) {
        write_ipa_with_plist_format(path, bundle_id, Some(icon), true);
    }

    fn write_ipa_with_plist_format(
        path: &Path,
        bundle_id: &str,
        icon: Option<Vec<u8>>,
        binary: bool,
    ) {
        let file = File::create(path).unwrap();
        let mut zip = ZipWriter::new(file);
        let options = SimpleFileOptions::default();
        let plist = plist::Value::Dictionary(main_plist(bundle_id));
        let bytes = serialize_plist(&plist, binary).unwrap();
        let mut entries: Vec<(&str, Vec<u8>)> = vec![
            ("Payload/Original.app/Info.plist", bytes),
            (
                "Payload/Original.app/PlugIns/Widget.appex/Info.plist",
                {
                    let mut dict = plist::Dictionary::new();
                    dict.insert(
                        "CFBundleIdentifier".to_string(),
                        plist::Value::String(format!("{bundle_id}.widget")),
                    );
                    let mut out = Vec::new();
                    plist::to_writer_binary(&mut out, &plist::Value::Dictionary(dict)).unwrap();
                    out
                },
            ),
            (
                "Payload/Original.app/PlugIns/Widget.appex/Widget",
                b"binary".to_vec(),
            ),
            (
                "Payload/Original.app/Watch/Watch.app/Info.plist",
                {
                    let mut dict = plist::Dictionary::new();
                    dict.insert(
                        "CFBundleIdentifier".to_string(),
                        plist::Value::String(format!("{bundle_id}.watchkitapp")),
                    );
                    dict.insert(
                        "WKCompanionAppBundleIdentifier".to_string(),
                        plist::Value::String(bundle_id.to_string()),
                    );
                    let mut out = Vec::new();
                    plist::to_writer_binary(&mut out, &plist::Value::Dictionary(dict)).unwrap();
                    out
                },
            ),
            ("Payload/Original.app/Assets.car", b"asset".to_vec()),
        ];
        if let Some(icon) = icon {
            entries.push(("Payload/Original.app/AppIcon60x60@2x.png", icon));
        }
        for (name, data) in entries {
            zip.start_file(name, options).unwrap();
            zip.write_all(&data).unwrap();
        }
        zip.finish().unwrap();
    }

    fn spec() -> IpaEditSpec {
        IpaEditSpec {
            display_name: "Renamed App".to_string(),
            bundle_id: "com.example.renamed".to_string(),
            auto_generate_bundle_id: false,
            team_id: String::new(),
            version: "2.0".to_string(),
            build_number: "7".to_string(),
            min_ios_version: "16.4".to_string(),
            remove_extensions: false,
            remove_device_limit: false,
            enable_file_sharing: false,
            force_debug_mode: false,
            extra_entitlements: String::new(),
        }
    }

    fn read_plist(archive: &mut ZipArchive<File>, name: &str) -> plist::Dictionary {
        let bytes = read_entry(archive, name).unwrap();
        parse_plist_dictionary(&bytes).unwrap()
    }

    fn names(archive: &mut ZipArchive<File>) -> Vec<String> {
        collect_names(archive)
    }

    #[test]
    fn parses_metadata_and_largest_icon() {
        let dir = TempDir::new();
        let ipa = dir.join("app.ipa");
        write_ipa(&ipa, "com.example.test");

        let info = parse_ipa(&ipa).unwrap();
        assert_eq!(info.display_name, "Original App");
        assert_eq!(info.bundle_id, "com.example.test");
        assert_eq!(info.version, "1.0");
        assert_eq!(info.build_number, "1");
        assert_eq!(info.min_ios_version, "15.0");
        assert!(info.size_bytes > 0);
        let (w, h) = png_dimensions(&info.icon_png).unwrap();
        assert_eq!((w, h), (120, 120));
        assert!(!has_chunk(&info.icon_png, b"CgBI"));
    }

    #[test]
    fn edit_changes_plist_and_removes_extensions() {
        let dir = TempDir::new();
        let original = dir.join("original.ipa");
        let output = dir.join("edited.ipa");
        write_ipa(&original, "com.example.test");
        let before = fs::read(&original).unwrap();

        let custom_icon = rgba_png(180, 180, [200, 10, 10, 255]);
        let icon_path = dir.join("custom.png");
        fs::write(&icon_path, &custom_icon).unwrap();

        let mut edits = spec();
        edits.remove_extensions = true;
        edits.remove_device_limit = true;
        edits.enable_file_sharing = true;

        let info = build_edited(&original, &output, Some(&icon_path), &edits).unwrap();
        assert_eq!(info.display_name, "Renamed App");
        assert_eq!(info.bundle_id, "com.example.renamed");
        assert_eq!(info.version, "2.0");
        assert_eq!(info.build_number, "7");
        assert_eq!(info.min_ios_version, "16.4");
        assert_eq!(fs::read(&original).unwrap(), before, "original must not change");

        let file = File::open(&output).unwrap();
        let mut archive = ZipArchive::new(file).unwrap();
        let all = names(&mut archive);
        assert!(!all.iter().any(|n| n.contains("PlugIns/") || n.contains("Watch/")));
        assert!(all.iter().any(|n| n == "Payload/Original.app/Assets.car"));

        let dict = read_plist(&mut archive, "Payload/Original.app/Info.plist");
        assert_eq!(
            dict.get("CFBundleDisplayName").unwrap().as_string(),
            Some("Renamed App")
        );
        assert_eq!(
            dict.get("CFBundleIdentifier").unwrap().as_string(),
            Some("com.example.renamed")
        );
        assert!(dict.get("UISupportedDevices").is_none());
        assert_eq!(
            dict.get("UIFileSharingEnabled").unwrap().as_boolean(),
            Some(true)
        );
        assert_eq!(
            dict.get("LSSupportsOpeningDocumentsInPlace")
                .unwrap()
                .as_boolean(),
            Some(true)
        );

        let icon = read_entry(&mut archive, "Payload/Original.app/AppIcon60x60@2x.png").unwrap();
        assert_eq!(icon, custom_icon);
        assert_eq!(png_dimensions(&info.icon_png), Some((180, 180)));
    }

    #[test]
    fn edit_rewrites_nested_bundle_ids() {
        let dir = TempDir::new();
        let original = dir.join("original.ipa");
        let output = dir.join("edited.ipa");
        write_ipa(&original, "com.example.test");

        let mut edits = spec();
        edits.display_name = "Keep Extensions".to_string();
        edits.bundle_id = "com.example.renamed".to_string();
        build_edited(&original, &output, None, &edits).unwrap();

        let file = File::open(&output).unwrap();
        let mut archive = ZipArchive::new(file).unwrap();
        let widget = read_plist(&mut archive, "Payload/Original.app/PlugIns/Widget.appex/Info.plist");
        assert_eq!(
            widget.get("CFBundleIdentifier").unwrap().as_string(),
            Some("com.example.renamed.widget")
        );
        let watch = read_plist(&mut archive, "Payload/Original.app/Watch/Watch.app/Info.plist");
        assert_eq!(
            watch.get("CFBundleIdentifier").unwrap().as_string(),
            Some("com.example.renamed.watchkitapp")
        );
        assert_eq!(
            watch
                .get("WKCompanionAppBundleIdentifier")
                .unwrap()
                .as_string(),
            Some("com.example.renamed")
        );
    }

    #[test]
    fn auto_bundle_id_is_deterministic_from_team() {
        let dir = TempDir::new();
        let original = dir.join("original.ipa");
        let output = dir.join("edited.ipa");
        write_ipa(&original, "com.example.test");

        let mut edits = spec();
        edits.auto_generate_bundle_id = true;
        edits.bundle_id = "ignored.value".to_string();
        edits.team_id = "U25DBX3KZ5".to_string();

        let first = build_edited(&original, &output, None, &edits).unwrap();
        assert_eq!(first.bundle_id, "com.example.test.U25DB");
        let second = build_edited(&original, &output, None, &edits).unwrap();
        assert_eq!(second.bundle_id, first.bundle_id);

        edits.team_id = String::new();
        assert!(build_edited(&original, &output, None, &edits).is_err());
    }

    #[test]
    fn parses_xml_info_plist_and_edit_keeps_xml() {
        let dir = TempDir::new();
        let original = dir.join("xml.ipa");
        let output = dir.join("edited.ipa");
        write_ipa_with_plist_format(
            &original,
            "com.example.xml",
            Some(rgba_png(60, 60, [1, 2, 3, 255])),
            false,
        );

        let parsed = parse_ipa(&original).unwrap();
        assert_eq!(parsed.bundle_id, "com.example.xml");

        let mut edits = spec();
        edits.display_name = "XML App".to_string();
        build_edited(&original, &output, None, &edits).unwrap();
        let file = File::open(&output).unwrap();
        let mut archive = ZipArchive::new(file).unwrap();
        let bytes = read_entry(&mut archive, "Payload/Original.app/Info.plist").unwrap();
        assert!(!is_binary_plist(&bytes));
        assert!(bytes.starts_with(b"<?xml"));
    }

    #[test]
    fn parse_extracts_and_converts_a_cgbi_icon() {
        let dir = TempDir::new();
        let ipa = dir.join("crushed.ipa");
        let bgra = [[0u8, 0, 255, 255]; 96 * 96];
        write_ipa_with_icon(&ipa, "com.example.crushed", cgbi_png(96, 96, &bgra));

        let info = parse_ipa(&ipa).unwrap();
        assert!(!info.icon_png.is_empty());
        assert!(!has_chunk(&info.icon_png, b"CgBI"));
        assert_eq!(png_dimensions(&info.icon_png), Some((96, 96)));
    }

    #[test]
    fn custom_icon_without_png_entry_reports_icon_unsupported() {
        let dir = TempDir::new();
        let original = dir.join("assets-only.ipa");
        let output = dir.join("out.ipa");
        let icon_path = dir.join("custom.png");
        write_ipa_with_plist_format(&original, "com.example.assets", None, true);
        fs::write(&icon_path, rgba_png(180, 180, [9, 9, 9, 255])).unwrap();

        // The app only has Assets.car icons: metadata still parses without a
        // preview icon, and an icon replacement must be reported honestly.
        let info = parse_ipa(&original).unwrap();
        assert!(info.icon_png.is_empty());

        let err = ipa_edit(
            original.display().to_string(),
            output.display().to_string(),
            icon_path.display().to_string(),
            spec(),
        )
        .unwrap_err();
        assert!(matches!(err, SidekickError::IpaIconUnsupported));

        // Without a custom icon the same edit succeeds (no false failure).
        let info = ipa_edit(
            original.display().to_string(),
            output.display().to_string(),
            String::new(),
            spec(),
        )
        .unwrap();
        assert_eq!(info.display_name, "Renamed App");
    }

    #[test]
    fn cgbi_icon_is_converted_to_standard_png() {
        // 2x2 BGRA premultiplied: opaque red, half-alpha green, transparent, opaque blue.
        let bgra = [
            [0, 0, 255, 255],
            [0, 128, 0, 128],
            [0, 0, 0, 0],
            [255, 0, 0, 255],
        ];
        let crushed = cgbi_png(2, 2, &bgra);
        assert!(has_chunk(&crushed, b"CgBI"));

        let standard = normalize_icon(&crushed).unwrap();
        assert!(!has_chunk(&standard, b"CgBI"));
        assert_eq!(png_dimensions(&standard), Some((2, 2)));

        let decoder = png::Decoder::new(Cursor::new(standard));
        let mut reader = decoder.read_info().unwrap();
        let mut buf = vec![0; reader.output_buffer_size().expect("buffer size")];
        let info = reader.next_frame(&mut buf).unwrap();
        assert_eq!((info.width, info.height), (2, 2));
        assert_eq!(info.color_type, png::ColorType::Rgba);
        assert_eq!(&buf[0..4], &[255, 0, 0, 255]);
        // 128/128 * 255 ~= 255 after un-premultiplying.
        assert_eq!(&buf[4..8], &[0, 255, 0, 128]);
        assert_eq!(&buf[8..12], &[0, 0, 0, 0]);
        assert_eq!(&buf[12..16], &[0, 0, 255, 255]);
    }

    #[test]
    fn validates_bundle_ids_and_entitlements() {
        assert!(validate_bundle_id("com.example.app").is_ok());
        assert!(validate_bundle_id("com.example.app.SK881").is_ok());
        assert!(validate_bundle_id("").is_err());
        assert!(validate_bundle_id("com..app").is_err());
        assert!(validate_bundle_id(".com.app").is_err());
        assert!(validate_bundle_id("com.app.").is_err());
        assert!(validate_bundle_id("com app").is_err());

        assert!(validate_entitlements("").is_ok());
        assert!(validate_entitlements(
            "<key>com.apple.security.application-groups</key><array><string>group.a</string></array>"
        )
        .is_ok());
        assert!(validate_entitlements(
            "<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>a</key><true/></dict></plist>"
        )
        .is_ok());
        assert!(validate_entitlements("<dict><key>a</key><true/></dict>").is_ok());
        assert!(validate_entitlements("<key>a</key>").is_err());
        assert!(validate_entitlements("not xml").is_err());
    }

    #[test]
    fn parses_xml_plist_with_the_apple_doctype() {
        // Real Info.plists carry the Apple DOCTYPE and CRLF-ish whitespace.
        let xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
                   <!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\"\n\
                   \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n\
                   <plist version=\"1.0\">\n\
                   <dict>\n\
                     <key>CFBundleIdentifier</key><string>com.example.doctype</string>\n\
                   </dict>\n\
                   </plist>\n";
        let value = plist::Value::from_reader(Cursor::new(xml.as_bytes()))
            .map_err(|e| e.to_string())
            .unwrap();
        let dict = value.as_dictionary().unwrap().clone();
        assert_eq!(
            dict.get("CFBundleIdentifier").unwrap().as_string(),
            Some("com.example.doctype")
        );
    }
}


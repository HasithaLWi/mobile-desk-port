//! Pure-Rust video frame decoding (`RawNv12` and `Jpeg` via `zune-jpeg`) into `Nv12Frame`.

use std::sync::{Arc, Mutex};

use bridge_protocol::{VideoCodec, VideoFrameHeader, VIDEO_HEADER_LEN};
use zune_jpeg::JpegDecoder;

use crate::viewport::Nv12Frame;

/// Shared latest-frame slot written by `bridge-daemon` and polled by the native `wgpu` viewport.
pub type LiveVideoSlot = Arc<Mutex<Option<(u64, Nv12Frame)>>>;

pub fn new_live_video_slot() -> LiveVideoSlot {
    Arc::new(Mutex::new(None))
}

/// Decodes a `Channel::Video` payload prefixed with [VideoFrameHeader] into an [Nv12Frame].
/// Returns `Ok(None)` for codecs awaiting external HW decode (`H264AnnexB`).
pub fn decode_video_payload_to_nv12(payload: &[u8]) -> Result<Option<(VideoFrameHeader, Nv12Frame)>, String> {
    if payload.len() < VIDEO_HEADER_LEN {
        return Err("video payload shorter than 16-byte header".into());
    }
    let header = VideoFrameHeader::decode(payload).map_err(|e| e.to_string())?;
    let body = &payload[VIDEO_HEADER_LEN..];

    match header.codec {
        VideoCodec::RawNv12 => {
            let w = header.width as usize;
            let h = header.height as usize;
            if w == 0 || h == 0 || (w % 2 != 0) || (h % 2 != 0) {
                return Err("raw NV12 dimensions must be non-zero even integers".into());
            }
            let y_len = w * h;
            let uv_len = y_len / 2;
            if body.len() < y_len + uv_len {
                return Err("raw NV12 payload truncated".into());
            }
            Ok(Some((
                header,
                Nv12Frame {
                    width: header.width as u32,
                    height: header.height as u32,
                    y_plane: body[..y_len].to_vec(),
                    uv_plane: body[y_len..y_len + uv_len].to_vec(),
                },
            )))
        }
        VideoCodec::Jpeg => {
            let mut decoder = JpegDecoder::new(std::io::Cursor::new(body));
            let rgb = decoder.decode().map_err(|e| format!("jpeg decode: {e:?}"))?;
            let info = decoder.info().ok_or_else(|| "missing jpeg info".to_string())?;
            let frame = rgb_to_nv12(&rgb, info.width as usize, info.height as usize)?;
            Ok(Some((header, frame)))
        }
        VideoCodec::H264AnnexB => Ok(None),
    }
}

/// Converts packed 3-byte RGB pixels into even-dimensioned NV12 (BT.709 limited range).
pub fn rgb_to_nv12(rgb: &[u8], width: usize, height: usize) -> Result<Nv12Frame, String> {
    let w = width & !1;
    let h = height & !1;
    if w == 0 || h == 0 {
        return Err("image dimensions too small for NV12".into());
    }
    if rgb.len() < width * height * 3 {
        return Err("RGB buffer smaller than declared dimensions".into());
    }
    let mut y_plane = vec![16u8; w * h];
    let mut uv_plane = vec![128u8; (w / 2) * (h / 2) * 2];

    for y in 0..h {
        let row_off = y * width * 3;
        for x in 0..w {
            let i = row_off + x * 3;
            let r = rgb[i] as f32;
            let g = rgb[i + 1] as f32;
            let b = rgb[i + 2] as f32;
            let luma = (16.0 + 0.183 * r + 0.614 * g + 0.062 * b).clamp(16.0, 235.0);
            y_plane[y * w + x] = luma as u8;

            if (y % 2 == 0) && (x % 2 == 0) {
                let u = (128.0 - 0.101 * r - 0.339 * g + 0.439 * b).clamp(16.0, 240.0);
                let v = (128.0 + 0.439 * r - 0.399 * g - 0.040 * b).clamp(16.0, 240.0);
                let uv_idx = ((y / 2) * (w / 2) + (x / 2)) * 2;
                uv_plane[uv_idx] = u as u8;
                uv_plane[uv_idx + 1] = v as u8;
            }
        }
    }

    Ok(Nv12Frame {
        width: w as u32,
        height: h as u32,
        y_plane,
        uv_plane,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_raw_nv12_and_converts_rgb() {
        let hdr = VideoFrameHeader {
            codec: VideoCodec::RawNv12,
            flags: 0,
            width: 4,
            height: 4,
            pts_us: 42,
        };
        let mut payload = hdr.encode().to_vec();
        payload.extend_from_slice(&vec![100u8; 16 + 8]);
        let (decoded_hdr, frame) = decode_video_payload_to_nv12(&payload).unwrap().unwrap();
        assert_eq!(decoded_hdr, hdr);
        assert_eq!(frame.y_plane.len(), 16);
        assert_eq!(frame.uv_plane.len(), 8);

        let rgb = vec![255u8; 4 * 4 * 3];
        let conv = rgb_to_nv12(&rgb, 4, 4).unwrap();
        assert_eq!(conv.y_plane.len(), 16);
        assert_eq!(conv.uv_plane.len(), 8);
    }
}

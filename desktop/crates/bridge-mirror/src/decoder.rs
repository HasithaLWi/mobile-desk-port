//! Video frame decoding (`RawNv12`, `Jpeg` via `zune-jpeg`, and `H264AnnexB` via `openh264`)
//! into planar `Nv12Frame` for zero-copy GPU upload in the native `wgpu` viewport.

use std::sync::{Arc, Mutex};

use bridge_protocol::{VideoCodec, VideoFrameHeader, VIDEO_HEADER_LEN};
use openh264::{decoder::Decoder as OpenH264Decoder, formats::YUVSource};
use zune_jpeg::JpegDecoder;

use crate::viewport::Nv12Frame;

/// Shared latest-frame slot written by `bridge-daemon` and polled by the native `wgpu` viewport.
pub type LiveVideoSlot = Arc<Mutex<Option<(u64, Nv12Frame)>>>;

pub fn new_live_video_slot() -> LiveVideoSlot {
    Arc::new(Mutex::new(None))
}

/// Stateful decoder preserving H.264 reference frames (DPB) across P-frames within a session.
#[derive(Default)]
pub struct VideoDecoder {
    h264: Option<OpenH264Decoder>,
}

impl VideoDecoder {
    pub fn new() -> Self {
        Self { h264: None }
    }

    pub fn reset(&mut self) {
        self.h264 = None;
    }

    /// Decodes one `Channel::Video` payload prefixed with [VideoFrameHeader] into an [Nv12Frame].
    /// Returns `Ok(None)` while H.264 awaits SPS/PPS or keyframe initialization.
    pub fn decode_payload(
        &mut self,
        payload: &[u8],
    ) -> Result<Option<(VideoFrameHeader, Nv12Frame)>, String> {
        if payload.len() < VIDEO_HEADER_LEN {
            return Err("video payload shorter than 16-byte header".into());
        }
        let header = VideoFrameHeader::decode(payload).map_err(|e| e.to_string())?;
        let body = &payload[VIDEO_HEADER_LEN..];

        match header.codec {
            VideoCodec::RawNv12 => decode_raw_nv12(header, body).map(Some),
            VideoCodec::Jpeg => decode_jpeg(header, body).map(Some),
            VideoCodec::H264AnnexB => {
                if body.is_empty() {
                    return Ok(None);
                }
                if self.h264.is_none() {
                    self.h264 = Some(
                        OpenH264Decoder::new()
                            .map_err(|e| format!("openh264 init: {e}"))?,
                    );
                }
                let decoder = self.h264.as_mut().expect("decoder initialized");
                let mut latest: Option<Nv12Frame> = None;
                let mut last_err: Option<String> = None;
                let mut saw_nalu = false;
                for nalu in openh264::nal_units(body) {
                    saw_nalu = true;
                    match decoder.decode(nalu) {
                        Ok(Some(yuv)) => {
                            let (w, h) = yuv.dimensions();
                            let (ys, us, vs) = yuv.strides();
                            if let Ok(frame) =
                                i420_to_nv12(yuv.y(), ys, yuv.u(), us, yuv.v(), vs, w, h)
                            {
                                latest = Some(frame);
                            }
                        }
                        Ok(None) => {}
                        Err(e) => {
                            last_err = Some(format!("openh264 decode: {e}"));
                        }
                    }
                }
                if let Some(frame) = latest {
                    Ok(Some((header, frame)))
                } else if let Some(err) = last_err {
                    Err(err)
                } else if !saw_nalu {
                    // Fallback if caller passed a raw single NALU without start code.
                    match decoder.decode(body) {
                        Ok(Some(yuv)) => {
                            let (w, h) = yuv.dimensions();
                            let (ys, us, vs) = yuv.strides();
                            let frame =
                                i420_to_nv12(yuv.y(), ys, yuv.u(), us, yuv.v(), vs, w, h)?;
                            Ok(Some((header, frame)))
                        }
                        Ok(None) => Ok(None),
                        Err(e) => Err(format!("openh264 decode: {e}")),
                    }
                } else {
                    Ok(None)
                }
            }
        }
    }
}

/// Stateless helper kept for `RawNv12` and `Jpeg` payloads.
pub fn decode_video_payload_to_nv12(
    payload: &[u8],
) -> Result<Option<(VideoFrameHeader, Nv12Frame)>, String> {
    if payload.len() < VIDEO_HEADER_LEN {
        return Err("video payload shorter than 16-byte header".into());
    }
    let header = VideoFrameHeader::decode(payload).map_err(|e| e.to_string())?;
    let body = &payload[VIDEO_HEADER_LEN..];

    match header.codec {
        VideoCodec::RawNv12 => decode_raw_nv12(header, body).map(Some),
        VideoCodec::Jpeg => decode_jpeg(header, body).map(Some),
        VideoCodec::H264AnnexB => Ok(None),
    }
}

fn decode_raw_nv12(
    header: VideoFrameHeader,
    body: &[u8],
) -> Result<(VideoFrameHeader, Nv12Frame), String> {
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
    Ok((
        header,
        Nv12Frame {
            width: header.width as u32,
            height: header.height as u32,
            y_plane: body[..y_len].to_vec(),
            uv_plane: body[y_len..y_len + uv_len].to_vec(),
        },
    ))
}

fn decode_jpeg(
    header: VideoFrameHeader,
    body: &[u8],
) -> Result<(VideoFrameHeader, Nv12Frame), String> {
    let mut decoder = JpegDecoder::new(std::io::Cursor::new(body));
    let rgb = decoder.decode().map_err(|e| format!("jpeg decode: {e:?}"))?;
    let info = decoder.info().ok_or_else(|| "missing jpeg info".to_string())?;
    let frame = rgb_to_nv12(&rgb, info.width as usize, info.height as usize)?;
    Ok((header, frame))
}

/// Converts strided planar I420 (OpenH264 output) into tightly packed NV12.
#[allow(clippy::too_many_arguments)]
pub fn i420_to_nv12(
    y: &[u8],
    y_stride: usize,
    u: &[u8],
    u_stride: usize,
    v: &[u8],
    v_stride: usize,
    width: usize,
    height: usize,
) -> Result<Nv12Frame, String> {
    let w = width & !1;
    let h = height & !1;
    if w == 0 || h == 0 {
        return Err("decoded H.264 frame too small".into());
    }
    let mut y_plane = vec![16u8; w * h];
    for row in 0..h {
        let src_start = row * y_stride;
        let src_end = src_start + w;
        if src_end > y.len() {
            return Err("I420 Y plane truncated".into());
        }
        let dst_start = row * w;
        y_plane[dst_start..dst_start + w].copy_from_slice(&y[src_start..src_end]);
    }
    let uv_w = w / 2;
    let uv_h = h / 2;
    let mut uv_plane = vec![128u8; uv_w * uv_h * 2];
    for row in 0..uv_h {
        let u_row = row * u_stride;
        let v_row = row * v_stride;
        if u_row + uv_w > u.len() || v_row + uv_w > v.len() {
            return Err("I420 chroma plane truncated".into());
        }
        let dst_row = row * uv_w * 2;
        for col in 0..uv_w {
            uv_plane[dst_row + col * 2] = u[u_row + col];
            uv_plane[dst_row + col * 2 + 1] = v[v_row + col];
        }
    }
    Ok(Nv12Frame {
        width: w as u32,
        height: h as u32,
        y_plane,
        uv_plane,
    })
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

    #[test]
    fn i420_to_nv12_handles_padded_strides() {
        let y = vec![100u8; 8 * 4]; // stride 8 for width 4
        let u = vec![50u8; 4 * 2]; // stride 4 for uv_w 2
        let v = vec![200u8; 4 * 2];
        let nv12 = i420_to_nv12(&y, 8, &u, 4, &v, 4, 4, 4).unwrap();
        assert_eq!(nv12.y_plane.len(), 16);
        assert_eq!(nv12.uv_plane, vec![50, 200, 50, 200, 50, 200, 50, 200]);
    }

    #[test]
    fn stateful_h264_decoder_initializes_and_handles_incomplete_nalu() {
        let mut dec = VideoDecoder::new();
        let hdr = VideoFrameHeader {
            codec: VideoCodec::H264AnnexB,
            flags: 0,
            width: 64,
            height: 64,
            pts_us: 1,
        };
        let mut payload = hdr.encode().to_vec();
        payload.extend_from_slice(&[0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E]);
        // Partial SPS may return Ok(None) or Err; must never panic.
        let _ = dec.decode_payload(&payload);
    }
}

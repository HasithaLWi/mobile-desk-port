//! H.264 Annex-B desktop encoder using `openh264` with fast RGBA downscale to I420.

use bridge_protocol::{VideoCodec, VideoFrameHeader};
use openh264::{
    encoder::{BitRate, Encoder, EncoderConfig, FrameRate, UsageType},
    formats::YUVSlices,
    OpenH264API,
};

pub struct H264DesktopEncoder {
    encoder: Encoder,
    width: usize,
    height: usize,
    y_buf: Vec<u8>,
    u_buf: Vec<u8>,
    v_buf: Vec<u8>,
}

impl H264DesktopEncoder {
    pub fn new(width: u32, height: u32, fps: u32, bitrate_bps: u32) -> Result<Self, String> {
        let w = (width.max(16) & !1) as usize;
        let h = (height.max(16) & !1) as usize;
        let config = EncoderConfig::new()
            .usage_type(UsageType::ScreenContentRealTime)
            .max_frame_rate(FrameRate::from_hz(fps.clamp(5, 60) as f32))
            .bitrate(BitRate::from_bps(bitrate_bps.clamp(500_000, 12_000_000)));
        let encoder = Encoder::with_api_config(OpenH264API::from_source(), config)
            .map_err(|e| format!("openh264 encoder init: {e}"))?;
        let y_len = w * h;
        let uv_len = (w / 2) * (h / 2);
        Ok(Self {
            encoder,
            width: w,
            height: h,
            y_buf: vec![16u8; y_len],
            u_buf: vec![128u8; uv_len],
            v_buf: vec![128u8; uv_len],
        })
    }

    pub fn width(&self) -> u32 {
        self.width as u32
    }

    pub fn height(&self) -> u32 {
        self.height as u32
    }

    /// Forces the next encoded frame to emit an IDR keyframe with SPS/PPS so clients lock on fast.
    pub fn force_keyframe(&mut self) {
        self.encoder.force_intra_frame();
    }

    /// Scales `rgba` into the encoder's even target dimensions, encodes H.264 Annex-B,
    /// and returns a framed payload prefixed with [VideoFrameHeader].
    pub fn encode_rgba_packet(
        &mut self,
        rgba: &[u8],
        src_w: u32,
        src_h: u32,
        pts_us: u64,
    ) -> Result<Vec<u8>, String> {
        rgba_scale_to_i420(
            rgba,
            src_w as usize,
            src_h as usize,
            &mut self.y_buf,
            &mut self.u_buf,
            &mut self.v_buf,
            self.width,
            self.height,
        )?;
        let slices = YUVSlices::new(
            (&self.y_buf, &self.u_buf, &self.v_buf),
            (self.width, self.height),
            (self.width, self.width / 2, self.width / 2),
        );
        let bitstream = self
            .encoder
            .encode(&slices)
            .map_err(|e| format!("openh264 encode: {e}"))?;
        let h264_bytes = bitstream.to_vec();
        let hdr = VideoFrameHeader {
            codec: VideoCodec::H264AnnexB,
            flags: 0,
            width: self.width as u16,
            height: self.height as u16,
            pts_us,
        };
        let mut out = Vec::with_capacity(bridge_protocol::VIDEO_HEADER_LEN + h264_bytes.len());
        out.extend_from_slice(&hdr.encode());
        out.extend_from_slice(&h264_bytes);
        Ok(out)
    }
}

/// Computes an even-dimensioned downscale target preserving aspect ratio for `max_long_side`.
pub fn fit_even_dimensions(src_w: u32, src_h: u32, max_long_side: u32) -> (u32, u32) {
    let sw = src_w.max(16) as f32;
    let sh = src_h.max(16) as f32;
    let long = sw.max(sh);
    let scale = if max_long_side == 0 || long <= max_long_side as f32 {
        1.0
    } else {
        max_long_side as f32 / long
    };
    let out_w = ((sw * scale).round() as u32).max(16) & !1;
    let out_h = ((sh * scale).round() as u32).max(16) & !1;
    (out_w, out_h)
}

#[allow(clippy::too_many_arguments)]
fn rgba_scale_to_i420(
    rgba: &[u8],
    src_w: usize,
    src_h: usize,
    y_out: &mut [u8],
    u_out: &mut [u8],
    v_out: &mut [u8],
    dst_w: usize,
    dst_h: usize,
) -> Result<(), String> {
    if src_w == 0 || src_h == 0 || rgba.len() < src_w * src_h * 4 {
        return Err("RGBA source buffer smaller than declared dimensions".into());
    }
    let uv_w = dst_w / 2;
    for dy in 0..dst_h {
        let sy = (dy * src_h) / dst_h;
        let src_row = sy * src_w * 4;
        let y_row = dy * dst_w;
        for dx in 0..dst_w {
            let sx = (dx * src_w) / dst_w;
            let i = src_row + sx * 4;
            let r = rgba[i] as i32;
            let g = rgba[i + 1] as i32;
            let b = rgba[i + 2] as i32;
            // Exact integer BT.709 limited-range conversion (matches shader & Android MediaCodec).
            let y = ((47 * r + 157 * g + 16 * b + 128) >> 8) + 16;
            y_out[y_row + dx] = y.clamp(16, 235) as u8;
            if (dy & 1 == 0) && (dx & 1 == 0) {
                let u = ((-25 * r - 87 * g + 112 * b + 128) >> 8) + 128;
                let v = ((112 * r - 102 * g - 10 * b + 128) >> 8) + 128;
                let uv_idx = (dy / 2) * uv_w + (dx / 2);
                u_out[uv_idx] = u.clamp(16, 240) as u8;
                v_out[uv_idx] = v.clamp(16, 240) as u8;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::decoder::VideoDecoder;

    #[test]
    fn h264_encoder_roundtrips_with_decoder() {
        let (w, h) = fit_even_dimensions(1920, 1080, 1280);
        assert_eq!((w, h), (1280, 720));

        let mut enc = H264DesktopEncoder::new(64, 64, 30, 1_000_000).unwrap();
        let mut rgba = vec![0u8; 64 * 64 * 4];
        for (i, px) in rgba.chunks_exact_mut(4).enumerate() {
            px[0] = ((i * 3) % 256) as u8;
            px[1] = ((i * 5) % 256) as u8;
            px[2] = 180;
            px[3] = 255;
        }
        let packet = enc.encode_rgba_packet(&rgba, 64, 64, 1000).unwrap();
        assert!(packet.len() > bridge_protocol::VIDEO_HEADER_LEN);

        let mut dec = VideoDecoder::new();
        let decoded = dec.decode_payload(&packet).unwrap();
        let (hdr, frame) = decoded.expect("expected decoded I-frame");
        assert_eq!(hdr.codec, VideoCodec::H264AnnexB);
        assert_eq!((frame.width, frame.height), (64, 64));
    }
}

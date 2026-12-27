use base64::Engine as _;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

/// Default maximum raw clipboard payload size (15 MiB).
pub const DEFAULT_MAX_BYTES: usize = 15 * 1024 * 1024;

/// Messages exchanged over both the local GNOME Unix socket and the Tailscale WebSocket.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum WireMessage {
    /// Clipboard content update (text as UTF-8, images as base64).
    Clip(ClipPayload),
    /// Initial handshake identifying the peer.
    Hello { device: String, version: u32 },
    /// Application-level keepalive request.
    Ping { ts: u64 },
    /// Application-level keepalive response.
    Pong { ts: u64 },
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClipPayload {
    /// Normalized MIME type: "text/plain", "image/png", "image/jpeg", or "image/webp".
    pub mime: String,
    /// Hex-encoded SHA-256 of `<mime>:<raw_bytes>` for loop-free deduplication.
    pub hash: String,
    /// UTF-8 string when `mime == "text/plain"`, otherwise standard base64 of the image bytes.
    pub data: String,
    /// Unix timestamp in milliseconds when copied.
    pub ts: u64,
}

impl ClipPayload {
    /// Compute the canonical content hash used on both Ubuntu and Android to suppress echo loops.
    pub fn compute_hash(mime: &str, raw_bytes: &[u8]) -> String {
        let mut hasher = Sha256::new();
        hasher.update(mime.as_bytes());
        hasher.update(b":");
        hasher.update(raw_bytes);
        hex::encode(hasher.finalize())
    }

    /// Normalize MIME type strings and verify that payload size and encoding are valid.
    pub fn validate(&mut self, max_bytes: usize) -> Result<(), String> {
        self.mime = normalize_mime(&self.mime)
            .ok_or_else(|| format!("unsupported mime type: {}", self.mime))?
            .to_string();

        if self.data.is_empty() {
            return Err("empty clipboard payload".to_string());
        }

        let raw_bytes: Vec<u8> = if self.mime == "text/plain" {
            if self.data.len() > max_bytes {
                return Err(format!("text payload exceeds {} bytes", max_bytes));
            }
            self.data.as_bytes().to_vec()
        } else {
            let decoded = base64::engine::general_purpose::STANDARD
                .decode(self.data.trim())
                .map_err(|e| format!("invalid base64 image payload: {e}"))?;
            if decoded.is_empty() {
                return Err("empty decoded image payload".to_string());
            }
            if decoded.len() > max_bytes {
                return Err(format!("image payload exceeds {} bytes", max_bytes));
            }
            decoded
        };

        let expected = Self::compute_hash(&self.mime, &raw_bytes);
        if self.hash.is_empty() {
            self.hash = expected;
        } else if !self.hash.eq_ignore_ascii_case(&expected) {
            // Recompute canonical hash if a client sent a mismatched value.
            self.hash = expected;
        }

        Ok(())
    }
}

/// Normalize platform-specific MIME types into our small canonical set.
pub fn normalize_mime(raw: &str) -> Option<&'static str> {
    let base = raw.split(';').next().unwrap_or(raw).trim().to_ascii_lowercase();
    match base.as_str() {
        "text/plain" | "utf8_string" | "string" | "text" => Some("text/plain"),
        "image/png" => Some("image/png"),
        "image/jpeg" | "image/jpg" => Some("image/jpeg"),
        "image/webp" => Some("image/webp"),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_common_mime_types() {
        assert_eq!(normalize_mime("text/plain;charset=utf-8"), Some("text/plain"));
        assert_eq!(normalize_mime("UTF8_STRING"), Some("text/plain"));
        assert_eq!(normalize_mime("image/png"), Some("image/png"));
        assert_eq!(normalize_mime("image/jpg"), Some("image/jpeg"));
        assert_eq!(normalize_mime("application/pdf"), None);
    }

    #[test]
    fn validates_text_and_computes_canonical_hash() {
        let mut clip = ClipPayload {
            mime: "text/plain;charset=utf-8".into(),
            hash: String::new(),
            data: "hello android".into(),
            ts: 123,
        };
        clip.validate(1024).expect("text should validate");
        assert_eq!(clip.mime, "text/plain");
        assert_eq!(clip.hash, ClipPayload::compute_hash("text/plain", b"hello android"));
    }

    #[test]
    fn validates_base64_image_and_enforces_size_limit() {
        let bytes = vec![0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a];
        let encoded = base64::engine::general_purpose::STANDARD.encode(&bytes);
        let mut clip = ClipPayload {
            mime: "image/png".into(),
            hash: ClipPayload::compute_hash("image/png", &bytes),
            data: encoded,
            ts: 456,
        };
        clip.validate(1024).expect("small image should validate");
        assert!(clip.validate(4).is_err(), "oversized image should fail");
    }

    #[test]
    fn roundtrips_wire_json() {
        let msg = WireMessage::Clip(ClipPayload {
            mime: "text/plain".into(),
            hash: "abc".into(),
            data: "test".into(),
            ts: 99,
        });
        let json = serde_json::to_string(&msg).unwrap();
        let parsed: WireMessage = serde_json::from_str(&json).unwrap();
        assert_eq!(msg, parsed);
    }
}

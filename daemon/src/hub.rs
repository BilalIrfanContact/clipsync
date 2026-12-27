use std::sync::Arc;
use tokio::sync::{Mutex, broadcast};

use crate::protocol::ClipPayload;

/// Identifies which side originated a clipboard event so we never echo it back to the sender.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PeerOrigin {
    LocalGnome,
    Remote(u64),
}

#[derive(Debug, Clone)]
pub struct BroadcastClip {
    pub origin: PeerOrigin,
    pub clip: ClipPayload,
}

/// Shared state that deduplicates clipboard updates and fans them out between GNOME and Tailscale peers.
pub struct ClipboardHub {
    pub max_bytes: usize,
    tx: broadcast::Sender<BroadcastClip>,
    latest: Mutex<Option<ClipPayload>>,
}

impl ClipboardHub {
    pub fn new(max_bytes: usize) -> Arc<Self> {
        let (tx, _) = broadcast::channel(32);
        Arc::new(Self {
            max_bytes,
            tx,
            latest: Mutex::new(None),
        })
    }

    /// Subscribe to clipboard broadcasts from other peers.
    pub fn subscribe(&self) -> broadcast::Receiver<BroadcastClip> {
        self.tx.subscribe()
    }

    /// Return the most recent synced clip (used to catch up a newly reconnected phone if desired).
    pub async fn latest(&self) -> Option<ClipPayload> {
        self.latest.lock().await.clone()
    }

    /// Validate, deduplicate by SHA-256 hash, and broadcast a new clipboard item to all other peers.
    /// Returns `Ok(true)` if forwarded, `Ok(false)` if it matched the last hash (duplicate/echo).
    pub async fn publish(&self, origin: PeerOrigin, mut clip: ClipPayload) -> Result<bool, String> {
        clip.validate(self.max_bytes)?;

        let mut guard = self.latest.lock().await;
        if let Some(prev) = guard.as_ref()
            && prev.hash == clip.hash
        {
            return Ok(false);
        }
        *guard = Some(clip.clone());
        drop(guard);

        let _ = self.tx.send(BroadcastClip { origin, clip });
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn deduplicates_identical_hash_to_prevent_echo_loops() {
        let hub = ClipboardHub::new(4096);
        let mut rx = hub.subscribe();

        let clip = ClipPayload {
            mime: "text/plain".into(),
            hash: String::new(),
            data: "copied once".into(),
            ts: 1,
        };

        assert!(hub.publish(PeerOrigin::LocalGnome, clip.clone()).await.unwrap());
        let received = rx.recv().await.unwrap();
        assert_eq!(received.origin, PeerOrigin::LocalGnome);
        assert_eq!(received.clip.data, "copied once");

        // Same clip coming back from remote peer must be suppressed.
        assert!(!hub.publish(PeerOrigin::Remote(1), clip).await.unwrap());
    }
}

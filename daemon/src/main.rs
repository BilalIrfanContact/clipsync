mod hub;
mod protocol;

use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use rand::Rng;
use serde::{Deserialize, Serialize};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream, UnixListener, UnixStream};
use tokio::sync::broadcast::error::RecvError;
use tokio_tungstenite::accept_hdr_async;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tokio_tungstenite::tungstenite::http::StatusCode;

use crate::hub::{ClipboardHub, PeerOrigin};
use crate::protocol::{DEFAULT_MAX_BYTES, WireMessage};

#[derive(Debug, Clone, Serialize, Deserialize)]
struct Config {
    bind: String,
    token: String,
    #[serde(default = "default_max_bytes")]
    max_bytes: usize,
}

fn default_max_bytes() -> usize {
    DEFAULT_MAX_BYTES
}

fn config_path() -> PathBuf {
    let base = std::env::var("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|_| {
            let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
            PathBuf::from(home).join(".config")
        });
    base.join("clipsync").join("config.json")
}

fn socket_path() -> PathBuf {
    if let Ok(runtime) = std::env::var("XDG_RUNTIME_DIR") {
        PathBuf::from(runtime).join("clipsync.sock")
    } else {
        PathBuf::from("/tmp/clipsync.sock")
    }
}

/// Load `~/.config/clipsync/config.json`, creating a secure default with a random token on first run.
fn load_or_create_config() -> Result<Config, Box<dyn std::error::Error>> {
    let path = config_path();
    if path.exists() {
        let raw = fs::read_to_string(&path)?;
        return Ok(serde_json::from_str(&raw)?);
    }

    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }

    let mut token_bytes = [0u8; 16];
    rand::rng().fill(&mut token_bytes);
    let cfg = Config {
        bind: "0.0.0.0:8765".to_string(),
        token: hex::encode(token_bytes),
        max_bytes: DEFAULT_MAX_BYTES,
    };

    let json = serde_json::to_string_pretty(&cfg)?;
    fs::write(&path, format!("{json}\n"))?;
    fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
    eprintln!("clipsyncd: created default config at {}", path.display());
    Ok(cfg)
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let cfg = load_or_create_config()?;
    let hub = ClipboardHub::new(cfg.max_bytes);
    let sock_path = socket_path();

    if sock_path.exists() {
        let _ = fs::remove_file(&sock_path);
    }

    let unix_listener = UnixListener::bind(&sock_path)?;
    fs::set_permissions(&sock_path, fs::Permissions::from_mode(0o600))?;

    let tcp_listener = TcpListener::bind(&cfg.bind).await?;
    eprintln!(
        "clipsyncd listening on ws://{}/ws and unix://{}",
        cfg.bind,
        sock_path.display()
    );

    let token = Arc::new(cfg.token);
    let next_peer_id = Arc::new(AtomicU64::new(1));

    let hub_unix = Arc::clone(&hub);
    let unix_task = tokio::spawn(async move {
        loop {
            match unix_listener.accept().await {
                Ok((stream, _)) => {
                    let h = Arc::clone(&hub_unix);
                    tokio::spawn(async move {
                        if let Err(e) = handle_gnome_client(stream, h).await {
                            eprintln!("clipsyncd: gnome socket closed ({e})");
                        }
                    });
                }
                Err(e) => {
                    eprintln!("clipsyncd: unix accept error: {e}");
                    tokio::time::sleep(Duration::from_millis(200)).await;
                }
            }
        }
    });

    let hub_ws = Arc::clone(&hub);
    let ws_task = tokio::spawn(async move {
        loop {
            match tcp_listener.accept().await {
                Ok((stream, addr)) => {
                    let h = Arc::clone(&hub_ws);
                    let tok = Arc::clone(&token);
                    let peer_id = next_peer_id.fetch_add(1, Ordering::Relaxed);
                    tokio::spawn(async move {
                        if let Err(e) = handle_ws_client(stream, addr.to_string(), peer_id, tok, h).await {
                            eprintln!("clipsyncd: peer #{peer_id} ({addr}) disconnected ({e})");
                        }
                    });
                }
                Err(e) => {
                    eprintln!("clipsyncd: tcp accept error: {e}");
                    tokio::time::sleep(Duration::from_millis(200)).await;
                }
            }
        }
    });

    tokio::select! {
        _ = tokio::signal::ctrl_c() => {
            eprintln!("clipsyncd: shutting down");
        }
        _ = unix_task => {}
        _ = ws_task => {}
    }

    cleanup_socket(&sock_path);
    Ok(())
}

fn cleanup_socket(path: &Path) {
    let _ = fs::remove_file(path);
}

/// Handle a local GNOME Shell extension connection over newline-delimited JSON.
async fn handle_gnome_client(
    stream: UnixStream,
    hub: Arc<ClipboardHub>,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    eprintln!("clipsyncd: GNOME extension connected");
    let (read_half, mut write_half) = stream.into_split();
    let mut reader = BufReader::new(read_half);
    let mut rx = hub.subscribe();
    let mut line = String::new();

    loop {
        tokio::select! {
            read_res = reader.read_line(&mut line) => {
                let n = read_res?;
                if n == 0 {
                    return Ok(());
                }
                let trimmed = line.trim();
                if !trimmed.is_empty() {
                    match serde_json::from_str::<WireMessage>(trimmed) {
                        Ok(WireMessage::Clip(clip)) => {
                            let mime = clip.mime.clone();
                            let len = clip.data.len();
                            match hub.publish(PeerOrigin::LocalGnome, clip).await {
                                Ok(true) => eprintln!("clipsyncd: ubuntu -> phone ({mime}, {len} chars)"),
                                Ok(false) => {}
                                Err(e) => eprintln!("clipsyncd: dropped local clip: {e}"),
                            }
                        }
                        Ok(WireMessage::Ping { ts }) => {
                            let pong = serde_json::to_string(&WireMessage::Pong { ts })?;
                            write_half.write_all(pong.as_bytes()).await?;
                            write_half.write_all(b"\n").await?;
                        }
                        Ok(WireMessage::Hello { device, .. }) => {
                            eprintln!("clipsyncd: local hello from {device}");
                        }
                        Ok(WireMessage::Pong { .. }) => {}
                        Err(e) => eprintln!("clipsyncd: invalid local json: {e}"),
                    }
                }
                line.clear();
            }
            event = rx.recv() => {
                match event {
                    Ok(item) if item.origin != PeerOrigin::LocalGnome => {
                        let json = serde_json::to_string(&WireMessage::Clip(item.clip))?;
                        write_half.write_all(json.as_bytes()).await?;
                        write_half.write_all(b"\n").await?;
                        write_half.flush().await?;
                    }
                    Ok(_) => {}
                    Err(RecvError::Lagged(skipped)) => {
                        eprintln!("clipsyncd: gnome socket lagged by {skipped} clips");
                    }
                    Err(RecvError::Closed) => return Ok(()),
                }
            }
        }
    }
}

/// Extract token from `Authorization: Bearer <tok>` or `/ws?token=<tok>` query string.
fn request_has_valid_token(req: &Request, expected: &str) -> bool {
    if let Some(auth) = req.headers().get("authorization").and_then(|v| v.to_str().ok())
        && let Some(bearer) = auth.strip_prefix("Bearer ")
        && bearer.trim() == expected
    {
        return true;
    }

    if let Some(query) = req.uri().query() {
        for pair in query.split('&') {
            if let Some((k, v)) = pair.split_once('=')
                && k == "token"
                && v == expected
            {
                return true;
            }
        }
    }

    false
}

/// Handle a remote Pixel 7a WebSocket connection over Tailscale.
async fn handle_ws_client(
    stream: TcpStream,
    addr: String,
    peer_id: u64,
    expected_token: Arc<String>,
    hub: Arc<ClipboardHub>,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let ws_stream = accept_hdr_async(stream, move |req: &Request, resp: Response| {
        if request_has_valid_token(req, &expected_token) {
            Ok(resp)
        } else {
            let mut err = ErrorResponse::new(Some("unauthorized".into()));
            *err.status_mut() = StatusCode::UNAUTHORIZED;
            Err(err)
        }
    })
    .await?;

    eprintln!("clipsyncd: peer #{peer_id} connected from {addr}");

    let (mut ws_write, mut ws_read) = ws_stream.split();
    let mut rx = hub.subscribe();
    let origin = PeerOrigin::Remote(peer_id);

    // Send a friendly hello on connect.
    let hello = serde_json::to_string(&WireMessage::Hello {
        device: "ubuntu".into(),
        version: 1,
    })?;
    ws_write.send(Message::Text(hello.into())).await?;

    // If Ubuntu already has a recent clip in memory, offer it right away so reconnecting catches up.
    if let Some(latest) = hub.latest().await {
        let json = serde_json::to_string(&WireMessage::Clip(latest))?;
        ws_write.send(Message::Text(json.into())).await?;
    }

    let mut ping_interval = tokio::time::interval(Duration::from_secs(25));

    loop {
        tokio::select! {
            _ = ping_interval.tick() => {
                ws_write.send(Message::Ping(Vec::new().into())).await?;
            }
            ws_msg = ws_read.next() => {
                match ws_msg {
                    Some(Ok(Message::Text(txt))) => {
                        match serde_json::from_str::<WireMessage>(&txt) {
                            Ok(WireMessage::Clip(clip)) => {
                                let mime = clip.mime.clone();
                                let len = clip.data.len();
                                match hub.publish(origin, clip).await {
                                    Ok(true) => eprintln!("clipsyncd: phone -> ubuntu ({mime}, {len} chars)"),
                                    Ok(false) => {}
                                    Err(e) => eprintln!("clipsyncd: dropped remote clip: {e}"),
                                }
                            }
                            Ok(WireMessage::Ping { ts }) => {
                                let pong = serde_json::to_string(&WireMessage::Pong { ts })?;
                                ws_write.send(Message::Text(pong.into())).await?;
                            }
                            Ok(WireMessage::Hello { device, .. }) => {
                                eprintln!("clipsyncd: peer #{peer_id} identified as {device}");
                            }
                            Ok(WireMessage::Pong { .. }) => {}
                            Err(e) => eprintln!("clipsyncd: invalid ws json from #{peer_id}: {e}"),
                        }
                    }
                    Some(Ok(Message::Ping(payload))) => {
                        ws_write.send(Message::Pong(payload)).await?;
                    }
                    Some(Ok(Message::Pong(_))) => {}
                    Some(Ok(Message::Close(_))) | None => {
                        return Ok(());
                    }
                    Some(Ok(_)) => {}
                    Some(Err(e)) => return Err(Box::new(e)),
                }
            }
            event = rx.recv() => {
                match event {
                    Ok(item) if item.origin != origin => {
                        let json = serde_json::to_string(&WireMessage::Clip(item.clip))?;
                        ws_write.send(Message::Text(json.into())).await?;
                    }
                    Ok(_) => {}
                    Err(RecvError::Lagged(skipped)) => {
                        eprintln!("clipsyncd: peer #{peer_id} lagged by {skipped} clips");
                    }
                    Err(RecvError::Closed) => return Ok(()),
                }
            }
        }
    }
}

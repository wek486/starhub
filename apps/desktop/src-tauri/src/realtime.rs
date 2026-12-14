//! WebSocket pushes are wake-ups only. The webview re-reads authenticated HTTP pages,
//! including after reconnect and when a heartbeat detects a lost final frame.
use super::{data, App};
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::time::Duration;
use tauri::{AppHandle, Emitter, Manager};
use tokio::time::{sleep, timeout, Instant};
use tokio_tungstenite::{connect_async, tungstenite::Message};

const SECOND: Duration = Duration::from_secs(1);
const DEADLINE: Duration = Duration::from_secs(8);

pub fn start(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        let mut delay = 1;
        loop {
            let state = app.state::<App>();
            let Ok(account) = state.account() else {
                delay = 1;
                sleep(SECOND).await;
                continue;
            };
            let start = Instant::now();
            let _ = listen(&app, &state, &account).await;
            if start.elapsed() >= Duration::from_secs(45) {
                delay = 1;
            }
            // Check account changes even during the longest offline backoff.
            for _ in 0..delay {
                if state.check(&account).is_err() {
                    delay = 0;
                    break;
                }
                sleep(SECOND).await;
            }
            delay = (delay * 2).clamp(1, 30);
        }
    });
}

async fn listen(app: &AppHandle, s: &App, account: &str) -> Option<()> {
    // Fixed gateway endpoint only. No bearer, ticket or cookie is included in the URL.
    let ticket = data(s.request(account, "POST", "/im/tickets", None).await.ok()?)
        .await
        .ok()?;
    let secret = ticket["ticket"].as_str()?;
    let endpoint = format!("ws://{}/im/ws", s.base.strip_prefix("http://")?);
    let (mut ws, _) = timeout(DEADLINE, connect_async(endpoint))
        .await
        .ok()?
        .ok()?;
    s.check(account).ok()?;
    let auth = json!({"t":"auth","ticket":secret}).to_string();
    timeout(DEADLINE, ws.send(Message::Text(auth.into())))
        .await
        .ok()?
        .ok()?;

    let mut heartbeat = Duration::ZERO;
    let mut next_ping = Instant::now();
    let mut deadline = Some(Instant::now() + DEADLINE);
    let mut version = String::new();
    loop {
        s.check(account).ok()?;
        let now = Instant::now();
        if deadline.is_some_and(|end| now >= end) {
            return None;
        }
        if !heartbeat.is_zero() && deadline.is_none() && now >= next_ping {
            timeout(DEADLINE, ws.send(Message::Text(r#"{"t":"ping"}"#.into())))
                .await
                .ok()?
                .ok()?;
            deadline = Some(now + DEADLINE);
            next_ping = now + heartbeat;
        }
        let Ok(frame) = timeout(SECOND, ws.next()).await else {
            continue;
        };
        s.check(account).ok()?;
        let text = match frame?.ok()? {
            Message::Text(text) => text,
            Message::Close(_) => return None,
            _ => continue,
        };
        let f: Value = serde_json::from_str(text.as_str()).ok()?;
        match f["t"].as_str()? {
            "ready" if heartbeat.is_zero() => {
                if f["userId"].as_str()? != account {
                    return None;
                }
                heartbeat = Duration::from_millis(f["heartbeatMs"].as_u64()?.clamp(1000, 30000));
                deadline = None;
                // The very first pong sets the baseline and triggers catch-up.
                continue;
            }
            _ if heartbeat.is_zero() => continue,
            "pong" => {
                deadline = None;
                let digest = f["v"].as_str()?;
                if version == digest {
                    continue;
                }
                version = digest.to_owned();
            }
            "msg" | "read" | "conv" => {}
            _ => continue,
        }
        let _ = app.emit("im-changed", ());
    }
}

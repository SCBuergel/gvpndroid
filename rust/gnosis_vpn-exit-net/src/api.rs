//! gnosis_vpn-server's HTTP API v1, the part the client uses: versions, ping, status, register, unregister.

use std::sync::Arc;

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as B64;
use serde::Deserialize;
use serde_json::json;

use crate::wg::{Key, PeerState, Server};

/// The gnosis_vpn-server release whose API this speaks; clients show it as the exit's version.
const SERVER_VERSION: &str = "0.7.2";

pub fn router(server: Arc<Server>) -> Router {
    Router::new()
        .route("/versions", get(|| async { Json(json!({ "versions": ["v1"], "latest": "v1", "server": SERVER_VERSION })) }))
        .route("/api/v1/ping", get(|| async { StatusCode::NO_CONTENT }))
        .route("/api/v1/status", get(status))
        .route("/api/v1/clients/register", post(register))
        .route("/api/v1/clients/unregister", post(unregister))
        .route("/api/v1/clients/status/{public_key}", get(client_status))
        .with_state(server)
}

#[derive(Deserialize)]
struct Input {
    public_key: String,
}

fn error(code: StatusCode, description: &str) -> Response {
    let reason = code.canonical_reason().unwrap_or("Error");
    (code, Json(json!({ "error": { "code": code.as_u16(), "reason": reason, "description": description } }))).into_response()
}

fn key(text: &str) -> Option<Key> {
    B64.decode(text).ok()?.try_into().ok()
}

async fn register(State(server): State<Arc<Server>>, Json(input): Json<Input>) -> Response {
    let Some(key) = key(&input.public_key) else {
        return error(StatusCode::UNPROCESSABLE_ENTITY, "public_key is not a WireGuard key");
    };
    match server.register(key) {
        Some((peer, newly_registered)) => {
            let code = if newly_registered { StatusCode::CREATED } else { StatusCode::OK };
            let body = json!({
                "public_key": input.public_key,
                "preshared_key": B64.encode(peer.preshared_key()),
                "ip": peer.ip,
                "newly_registered": newly_registered,
                "server_public_key": B64.encode(server.public_key()),
            });
            (code, Json(body)).into_response()
        }
        None => error(StatusCode::NOT_FOUND, "No free IP available"),
    }
}

async fn unregister(State(server): State<Arc<Server>>, Json(input): Json<Input>) -> Response {
    match key(&input.public_key) {
        Some(key) if server.remove(&key) => StatusCode::NO_CONTENT.into_response(),
        _ => error(StatusCode::NOT_FOUND, "Peer not found"),
    }
}

async fn client_status(State(server): State<Arc<Server>>, Path(public_key): Path<String>) -> Response {
    match key(&public_key).and_then(|k| server.peer(&k)) {
        Some(peer) => {
            let state = match peer.state() {
                PeerState::Connected => "Connected",
                PeerState::Expired => "Expired",
                PeerState::NeverConnected => "NeverConnected",
            };
            Json(json!({ "public_key": public_key, "ip": peer.ip, "state": state })).into_response()
        }
        None => error(StatusCode::NOT_FOUND, "Client not registered"),
    }
}

async fn status(State(server): State<Arc<Server>>) -> Response {
    let (total, available, connected) = server.slots();
    let [one, five, fifteen] = load_avg();
    let nproc = std::thread::available_parallelism().map_or(1, |n| n.get());
    Json(json!({
        "slots": { "total": total, "available": available, "connected": connected },
        "load_avg": { "one": one, "five": five, "fifteen": fifteen, "nproc": nproc },
    }))
    .into_response()
}

/// /proc/loadavg; an Android app may not read it, then the load is reported as 0.
fn load_avg() -> [f32; 3] {
    let text = std::fs::read_to_string("/proc/loadavg").unwrap_or_default();
    let mut v = text.split(' ').map(|x| x.parse().unwrap_or(0.0));
    std::array::from_fn(|_| v.next().unwrap_or(0.0))
}

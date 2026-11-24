//! Checking a remote speech-to-text setting without recording anything: ask
//! the service which models the key can use.
//!
//! OpenAI-style services list them at the `models` endpoint next to
//! `audio/transcriptions`; asking it tells us whether the endpoint exists and
//! whether the key is accepted. OpenRouter serves its list to anyone, so its
//! list says nothing about the key; that one is asked directly, and a single
//! model is looked up instead of scanning its list.

use crate::config::Transcription;
use std::time::Duration;

const TIMEOUT: Duration = Duration::from_secs(15);

/// What a check found.
#[derive(Debug, PartialEq)]
pub enum Verdict {
    /// The key works and the service listed the model.
    Works(String),
    /// The key works, but the model could not be confirmed.
    Unsure(String),
    /// Something is wrong with the key, the endpoint or the setting.
    Failed(String),
}

struct Reply {
    status: reqwest::StatusCode,
    body: String,
}

/// The `models` endpoint that goes with an OpenAI-style
/// `audio/transcriptions` URL.
pub fn models_url(transcription_url: &str) -> Option<String> {
    let url = transcription_url.trim().trim_end_matches('/');
    for suffix in ["/audio/transcriptions", "/transcriptions"] {
        if let Some(base) = url.strip_suffix(suffix) {
            return Some(format!("{base}/models"));
        }
    }
    None
}

/// Asks the configured service about the key and the model. Blocking: call it
/// from a thread of its own.
pub fn check(setting: &Transcription) -> Verdict {
    check_remote(setting).unwrap_or_else(Verdict::Failed)
}

fn check_remote(setting: &Transcription) -> Result<Verdict, String> {
    let resolved = setting.resolve().ok_or_else(|| {
        if setting.provider == "local" {
            "Local speech needs no API key.".to_string()
        } else if setting.provider == "custom" {
            "Set the endpoint, the model and the API key first.".to_string()
        } else if setting.provider.is_empty() {
            "Pick a speech-to-text service first.".to_string()
        } else {
            "Set the API key first.".to_string()
        }
    })?;
    let grassline_proto::Transcription::Remote { url, model, key } = resolved else {
        return Err("Local speech needs no API key.".into());
    };
    let models = models_url(&url).ok_or_else(|| {
        format!("{url} does not look like an OpenAI-style audio/transcriptions endpoint")
    })?;
    let client = reqwest::blocking::Client::builder()
        .timeout(TIMEOUT)
        .build()
        .map_err(|e| format!("Cannot make an HTTP client: {e}"))?;

    // OpenRouter's model list is public, so a 200 there does not mean the key
    // was accepted.
    let openrouter = setting.provider == "openrouter";
    if openrouter {
        let key_url = "https://openrouter.ai/api/v1/key";
        let reply = get(&client, key_url, &key)?;
        expect_success(&reply, key_url)?;
    }

    let reply = get(&client, &models, &key)?;
    if !reply.status.is_success() {
        // A custom server may transcribe without offering a model list.
        if setting.provider == "custom" && matches!(reply.status.as_u16(), 404 | 405) {
            return Ok(Verdict::Unsure(format!(
                "The service did not offer a model list ({}), so the key and model could not be checked.",
                reply.status
            )));
        }
        expect_success(&reply, &models)?;
    }
    let Some(ids) = listed_models(&reply.body).filter(|ids| !ids.is_empty()) else {
        return Ok(Verdict::Unsure(format!(
            "The API key works, but {models} did not list its models, so {model} could not be checked."
        )));
    };
    if ids.iter().any(|id| id == &model) {
        return Ok(Verdict::Works(format!(
            "The API key works and {model} is available."
        )));
    }
    if openrouter {
        // Its list leaves some audio models out; ask about this one directly.
        let one = format!("{models}/{model}/endpoints");
        let reply = get(&client, &one, &key)?;
        return match reply.status.as_u16() {
            200..=299 => Ok(Verdict::Works(format!(
                "The API key works and {model} is available."
            ))),
            401 | 403 => Err(format!(
                "The service rejected the API key ({}).",
                reply.status
            )),
            404 => Ok(Verdict::Unsure(format!(
                "The API key works, but OpenRouter does not know {model}. Check the model name."
            ))),
            _ => Err(answered(&one, &reply)),
        };
    }
    Ok(Verdict::Unsure(format!(
        "The API key works, but {model} is not among the models listed at {models}. Check the model name."
    )))
}

fn get(client: &reqwest::blocking::Client, url: &str, key: &str) -> Result<Reply, String> {
    let response = client
        .get(url)
        .bearer_auth(key)
        .send()
        .map_err(|e| format!("Cannot reach {url}: {e}"))?;
    let status = response.status();
    let body = response.text().unwrap_or_default();
    Ok(Reply { status, body })
}

fn expect_success(reply: &Reply, url: &str) -> Result<(), String> {
    if reply.status.is_success() {
        return Ok(());
    }
    Err(match reply.status.as_u16() {
        401 | 403 => format!("The service rejected the API key ({}).", reply.status),
        404 => format!("{url} was not found (404). Check the endpoint."),
        _ => answered(url, reply),
    })
}

fn answered(url: &str, reply: &Reply) -> String {
    match error_detail(&reply.body) {
        detail if detail.is_empty() => format!("{url} answered {}.", reply.status),
        detail => format!("{url} answered {}: {detail}", reply.status),
    }
}

/// What a service said went wrong, from its JSON or its first line.
fn error_detail(body: &str) -> String {
    let detail = serde_json::from_str::<serde_json::Value>(body)
        .ok()
        .and_then(|v| {
            v.pointer("/error/message")
                .or_else(|| v.get("message"))
                .or_else(|| v.get("detail"))
                .and_then(|m| m.as_str())
                .map(str::to_string)
        })
        .unwrap_or_else(|| body.lines().next().unwrap_or("").trim().to_string());
    detail.chars().take(240).collect()
}

/// The ids in an OpenAI-style `{"data": [{"id": …}]}` answer. `None` when the
/// body is not such a list.
fn listed_models(body: &str) -> Option<Vec<String>> {
    let value: serde_json::Value = serde_json::from_str(body).ok()?;
    let list = value
        .get("data")
        .or_else(|| value.get("models"))?
        .as_array()?;
    Some(
        list.iter()
            .filter_map(|m| {
                m.get("id")
                    .or_else(|| m.get("name"))
                    .and_then(|id| id.as_str())
                    .map(str::to_string)
            })
            .collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};

    /// A one-request HTTP server: answers with `body`, and hands back the
    /// request it received.
    fn serve(status: &str, body: &str) -> (String, std::thread::JoinHandle<String>) {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let response = format!(
            "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let handle = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut buf = [0u8; 8192];
            let n = stream.read(&mut buf).unwrap();
            let request = String::from_utf8_lossy(&buf[..n]).into_owned();
            stream.write_all(response.as_bytes()).unwrap();
            request
        });
        (format!("http://{addr}"), handle)
    }

    fn setting(url: String, model: &str) -> Transcription {
        Transcription {
            provider: "custom".into(),
            key: "secret".into(),
            model: model.into(),
            url: format!("{url}/v1/audio/transcriptions"),
        }
    }

    #[test]
    fn models_url_drops_the_transcription_path() {
        assert_eq!(
            models_url("https://api.openai.com/v1/audio/transcriptions").as_deref(),
            Some("https://api.openai.com/v1/models")
        );
        assert_eq!(
            models_url("https://api.groq.com/openai/v1/audio/transcriptions/").as_deref(),
            Some("https://api.groq.com/openai/v1/models")
        );
        assert_eq!(
            models_url("http://localhost:8000/v1/transcriptions").as_deref(),
            Some("http://localhost:8000/v1/models")
        );
        assert_eq!(models_url("http://localhost:8000/v1"), None);
    }

    #[test]
    fn reads_the_ids_in_a_model_list() {
        assert_eq!(
            listed_models(r#"{"data":[{"id":"whisper-1"},{"id":"gpt-transcribe"}]}"#).unwrap(),
            ["whisper-1", "gpt-transcribe"]
        );
        assert_eq!(
            listed_models(r#"{"models":[{"name":"whisper-1"}]}"#).unwrap(),
            ["whisper-1"]
        );
        assert!(listed_models("not json").is_none());
    }

    #[test]
    fn a_listed_model_is_confirmed_with_the_key() {
        let (url, server) = serve(
            "200 OK",
            r#"{"data":[{"id":"whisper-1"},{"id":"test-model"}]}"#,
        );
        let verdict = check(&setting(url, "test-model"));
        assert!(
            matches!(&verdict, Verdict::Works(m) if m.contains("test-model")),
            "{verdict:?}"
        );
        let request = server.join().unwrap().to_lowercase();
        assert!(
            request.contains("authorization: bearer secret"),
            "{request}"
        );
        assert!(request.starts_with("get /v1/models "), "{request}");
    }

    #[test]
    fn a_model_missing_from_the_list_is_not_confirmed() {
        let (url, server) = serve("200 OK", r#"{"data":[{"id":"whisper-1"}]}"#);
        let verdict = check(&setting(url, "typo"));
        server.join().unwrap();
        assert!(
            matches!(&verdict, Verdict::Unsure(m) if m.contains("typo")),
            "{verdict:?}"
        );
    }

    #[test]
    fn a_rejected_key_is_an_error() {
        let (url, server) = serve(
            "401 Unauthorized",
            r#"{"error":{"message":"Invalid API Key"}}"#,
        );
        let verdict = check(&setting(url, "whisper-1"));
        server.join().unwrap();
        assert!(
            matches!(&verdict, Verdict::Failed(m) if m.contains("rejected")),
            "{verdict:?}"
        );
    }

    #[test]
    fn a_custom_endpoint_without_a_model_list_is_not_confirmed() {
        let (url, server) = serve("404 Not Found", "Not Found");
        let verdict = check(&setting(url, "whisper-1"));
        server.join().unwrap();
        assert!(
            matches!(&verdict, Verdict::Unsure(m) if m.contains("model list")),
            "{verdict:?}"
        );
    }
}

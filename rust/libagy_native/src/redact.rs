const SECRET_KEYS: &[&str] = &[
    "access_token",
    "access-token",
    "accesstoken",
    "refresh_token",
    "refresh-token",
    "refreshtoken",
    "id_token",
    "id-token",
    "idtoken",
    "csrf_token",
    "csrf-token",
    "csrftoken",
    "auth_token",
    "auth-token",
    "authtoken",
    "oauth_token",
    "oauth-token",
    "oauthtoken",
    "client_secret",
    "client-secret",
    "clientsecret",
    "device_code",
    "device-code",
    "devicecode",
    "code_verifier",
    "code-verifier",
    "codeverifier",
    "session_state",
    "session-state",
    "sessionstate",
    "password",
    "passwd",
    "api_key",
    "api-key",
    "apikey",
    "secret",
];

pub fn safe_url(value: &str) -> String {
    if value.is_empty() {
        return "<url>".to_string();
    }
    let Some(scheme_end) = value.find("://") else {
        return "<url>".to_string();
    };
    let scheme = &value[..scheme_end];
    if scheme.is_empty() || !scheme.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'+' || b == b'-' || b == b'.') {
        return "<url>".to_string();
    }
    let after_scheme = &value[scheme_end + 3..];
    let authority_end = after_scheme
        .find(|c| c == '/' || c == '?' || c == '#')
        .unwrap_or(after_scheme.len());
    let authority = &after_scheme[..authority_end];
    // Strip userinfo if present (user:pass@host)
    let host_port = match authority.rfind('@') {
        Some(at) => &authority[at + 1..],
        None => authority,
    };
    if host_port.is_empty() {
        return "<url>".to_string();
    }
    format!("{}://{}/<redacted>", scheme.to_ascii_lowercase(), host_port)
}

fn is_url_char(b: u8) -> bool {
    !b.is_ascii_whitespace() && !matches!(b, b'"' | b'\'' | b'<' | b'>')
}

fn redact_urls(input: &str) -> String {
    let bytes = input.as_bytes();
    let lower = input.to_ascii_lowercase();
    let mut out = String::with_capacity(input.len());
    let mut i = 0usize;
    while i < bytes.len() {
        let rest_lower = &lower[i..];
        let matched = rest_lower.starts_with("https://")
            || rest_lower.starts_with("http://")
            || rest_lower.starts_with("wss://")
            || rest_lower.starts_with("ws://");
        if matched {
            let mut end = i;
            while end < bytes.len() && is_url_char(bytes[end]) {
                end += 1;
            }
            out.push_str(&safe_url(&input[i..end]));
            i = end;
        } else {
            let ch = input[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

fn is_bearer_token_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'~' | b'+' | b'/' | b'-' | b'=')
}

fn is_boundary_before(bytes: &[u8], pos: usize) -> bool {
    if pos == 0 {
        return true;
    }
    let prev = bytes[pos - 1];
    !prev.is_ascii_alphanumeric() && prev != b'_' && prev != b'-'
}

fn redact_secret_fields_and_headers(input: &str) -> String {
    let bytes = input.as_bytes();
    let lower = input.to_ascii_lowercase();
    let mut out = String::with_capacity(input.len());
    let mut i = 0usize;

    while i < bytes.len() {
        // 1. Check "Bearer <token>"
        if is_boundary_before(bytes, i) && lower[i..].starts_with("bearer") {
            let mut ws = i + 6;
            if ws < bytes.len() && bytes[ws].is_ascii_whitespace() {
                while ws < bytes.len() && bytes[ws].is_ascii_whitespace() {
                    ws += 1;
                }
                let mut end = ws;
                while end < bytes.len() && is_bearer_token_char(bytes[end]) {
                    end += 1;
                }
                if end > ws {
                    out.push_str(&input[i..ws]);
                    out.push_str("<redacted>");
                    i = end;
                    continue;
                }
            }
        }

        // 2. Check sensitive headers: authorization / cookie
        if is_boundary_before(bytes, i) {
            let hdr_key = if lower[i..].starts_with("authorization") {
                Some(13usize)
            } else if lower[i..].starts_with("cookie") {
                Some(6usize)
            } else {
                None
            };
            if let Some(klen) = hdr_key {
                let mut pos = i + klen;
                if pos < bytes.len() && bytes[pos] == b'"' {
                    pos += 1;
                }
                while pos < bytes.len() && (bytes[pos] == b' ' || bytes[pos] == b'\t') {
                    pos += 1;
                }
                if pos < bytes.len() && (bytes[pos] == b':' || bytes[pos] == b'=') {
                    pos += 1;
                    while pos < bytes.len() && (bytes[pos] == b' ' || bytes[pos] == b'\t') {
                        pos += 1;
                    }
                    let mut end = pos;
                    while end < bytes.len() && !matches!(bytes[end], b',' | b'}' | b'\r' | b'\n') {
                        end += 1;
                    }
                    if end > pos {
                        out.push_str(&input[i..pos]);
                        out.push_str("<redacted>");
                        i = end;
                        continue;
                    }
                }
            }
        }

        // 3. Check secret key fields: key[:=]value
        if is_boundary_before(bytes, i) {
            let mut matched_key = None;
            for &key in SECRET_KEYS {
                if lower[i..].starts_with(key) {
                    matched_key = Some(key.len());
                    break;
                }
            }
            if let Some(klen) = matched_key {
                let mut pos = i + klen;
                if pos < bytes.len() && bytes[pos] == b'"' {
                    pos += 1;
                }
                while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
                    pos += 1;
                }
                if pos < bytes.len() && (bytes[pos] == b':' || bytes[pos] == b'=') {
                    pos += 1;
                    while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
                        pos += 1;
                    }
                    if pos < bytes.len() && bytes[pos] == b'"' {
                        pos += 1;
                    }
                    let mut end = pos;
                    while end < bytes.len()
                        && !bytes[end].is_ascii_whitespace()
                        && !matches!(bytes[end], b'"' | b'\'' | b',' | b';' | b'&' | b'}')
                    {
                        end += 1;
                    }
                    if end > pos {
                        out.push_str(&input[i..pos]);
                        out.push_str("<redacted>");
                        i = end;
                        continue;
                    }
                }
            }
        }

        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

pub fn redact_line(line: &str) -> String {
    if line.is_empty() {
        return String::new();
    }
    let with_urls = redact_urls(line);
    redact_secret_fields_and_headers(&with_urls)
}

pub fn redact_log(line: &str) -> String {
    if line.is_empty() {
        return String::new();
    }
    redact_secret_fields_and_headers(line)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_safe_url() {
        assert_eq!(
            safe_url("HTTPS://127.0.0.1:45157/index.html?csrf=secret"),
            "https://127.0.0.1:45157/<redacted>"
        );
        assert_eq!(safe_url("not-a-url"), "<url>");
        assert_eq!(safe_url(""), "<url>");
    }

    #[test]
    fn test_redact_line() {
        let raw = "GET https://example.com/cb?code=123 Authorization: Bearer ya29.abc-123 api_key=\"sk-12345\"";
        let out = redact_line(raw);
        assert!(out.contains("https://example.com/<redacted>"));
        assert!(!out.contains("ya29.abc-123"));
        assert!(!out.contains("sk-12345"));
    }
}

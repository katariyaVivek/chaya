//! A small HTTP server for the download tests, standing in for a video site's file server: it serves one file
//! at any path, or several at their own (a stream's playlist and pieces), honours `Range`, and can ignore it,
//! refuse, drop the connection part-way, or send slowly. Nothing reaches the internet.

use std::collections::{HashMap, HashSet};
use std::fmt;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::Duration;

/// A synchronization or observation callback attached to a specific request path on [`TestServer`].
#[derive(Clone)]
pub struct PathHook(Arc<dyn Fn(&str) + Send + Sync>);

impl PathHook {
    pub fn new(f: impl Fn(&str) + Send + Sync + 'static) -> Self {
        Self(Arc::new(f))
    }

    fn call(&self, path: &str) {
        (self.0)(path);
    }
}

impl fmt::Debug for PathHook {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("PathHook(..)")
    }
}

/// Holds a path's answers back until the test opens it: a slow server whose wait ends when the test says so, not after
/// a time that a busy computer can overrun.
#[derive(Clone, Default)]
pub struct Gate(Arc<(Mutex<bool>, Condvar)>);

impl Gate {
    /// For [`Behaviour::on_path`].
    pub fn hook(&self) -> PathHook {
        let gate = self.clone();
        PathHook::new(move |_| {
            let (open, opened) = &*gate.0;
            drop(opened.wait_while(open.lock().unwrap(), |open| !*open).unwrap());
        })
    }

    pub fn open(&self) {
        let (open, opened) = &*self.0;
        *open.lock().unwrap() = true;
        opened.notify_all();
    }
}

#[derive(Clone, Debug, Default)]
pub struct Behaviour {
    /// Answer every request with this status and no body.
    pub status: Option<u16>,
    /// Send the whole file with 200 even when a range is asked for.
    pub ignore_range: bool,
    /// Close the first connection for each path after this many bytes of the body.
    pub cut_first_after: Option<usize>,
    /// Close connections for a path (matched lowercased) after this many bytes of the body for the first
    /// `Some(n)` body responses, or always when `None`.
    pub path_cut_after: HashMap<String, (usize, Option<usize>)>,
    /// Pause between 16 KiB pieces of the body.
    pub chunk_delay: Duration,
    /// Pause before answering each request.
    pub response_delay: Duration,
    /// Pause after answering, before the connection's thread ends: a server slow to tidy up, as a thread descheduled
    /// at the wrong moment is.
    pub linger: Duration,
    /// Answer a range with an end ("bytes=a-b") with the whole file, as a server that serves no pieces does.
    pub refuse_pieces: bool,
    /// Answer a range with an end ("bytes=a-b") with this status.
    pub bounded_range_status: Option<u16>,
    /// Answer requests for this path, and only this one, with 403.
    pub refuse_path: Option<String>,
    /// For requests to a path (matched lowercased), answer with this status for the first `Some(n)`
    /// requests, or always when `None`.
    pub path_status: HashMap<String, (u16, Option<usize>)>,
    /// Optional synchronization hook invoked when a request for a path (matched lowercased) arrives,
    /// before writing the response.
    pub on_path: HashMap<String, PathHook>,
    /// Optional synchronization hook invoked after the response for a path (matched lowercased) has
    /// been written, flushed, and closed.
    pub after_path: HashMap<String, PathHook>,
    /// For bounded range requests starting at a byte offset, answer with this status for the first `Some(n)`
    /// requests, or always when `None`.
    pub range_status: HashMap<usize, (u16, Option<usize>)>,
    /// Pause before answering requests for a range starting at this byte offset.
    pub range_delay: HashMap<usize, Duration>,
    /// Answer non-ranged requests for this path with an unsolicited 206 Partial Content.
    pub unsolicited_206_path: Option<String>,
    /// Limit how many non-ranged requests to `unsolicited_206_path` receive an unsolicited 206 (`None` = always).
    pub unsolicited_206_limit: Option<usize>,
    /// Override (`Some(Some(value))`) or omit (`Some(None)`) the `Content-Range` header on 206 responses.
    pub content_range_override: Option<Option<String>>,
    /// Override the number of body bytes sent on 206 responses (for truncated or oversized 206 testing).
    pub partial_206_len: Option<usize>,
    /// Limit how many 206 responses apply `partial_206_len` (`None` = always).
    pub partial_206_limit: Option<usize>,
    /// Send 200 responses with `Transfer-Encoding: chunked` instead of `Content-Length`.
    pub chunked_200: bool,
    /// Send 206 responses with `Transfer-Encoding: chunked` instead of `Content-Length`.
    pub chunked_206: bool,
}

/// One file served at any path, or files at their paths (anything else is not found).
enum Files {
    One(Vec<u8>),
    At(HashMap<String, Vec<u8>>),
}

pub struct TestServer {
    port: u16,
    requests: Arc<Mutex<Vec<String>>>,
    max_in_flight: Arc<AtomicUsize>,
}

impl TestServer {
    /// Serves `body` at any path.
    pub fn start(body: Vec<u8>, behaviour: Behaviour) -> TestServer {
        TestServer::serving(Files::One(body), behaviour)
    }

    /// Serves each file at its path ("/index.m3u8"); paths are matched lowercased.
    pub fn with_files(files: Vec<(String, Vec<u8>)>, behaviour: Behaviour) -> TestServer {
        TestServer::serving(Files::At(files.into_iter().map(|(p, b)| (p.to_lowercase(), b)).collect()), behaviour)
    }

    fn serving(files: Files, behaviour: Behaviour) -> TestServer {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let requests = Arc::new(Mutex::new(Vec::new()));
        let seen = requests.clone();
        let files = Arc::new(files);
        let cut = Arc::new(Mutex::new(HashSet::new()));
        let cut_hits = Arc::new(Mutex::new(HashMap::new()));
        let path_hits = Arc::new(Mutex::new(HashMap::new()));
        let range_hits = Arc::new(Mutex::new(HashMap::new()));
        let unsolicited_206_hits = Arc::new(AtomicUsize::new(0));
        let partial_206_hits = Arc::new(AtomicUsize::new(0));
        let in_flight = Arc::new(AtomicUsize::new(0));
        let max_in_flight = Arc::new(AtomicUsize::new(0));
        let max_seen = max_in_flight.clone();
        thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(stream) = stream else { continue };
                let (files, behaviour, seen, cut, cut_hits, path_hits, range_hits) = (
                    files.clone(),
                    behaviour.clone(),
                    seen.clone(),
                    cut.clone(),
                    cut_hits.clone(),
                    path_hits.clone(),
                    range_hits.clone(),
                );
                let (unsolicited_206_hits, partial_206_hits) = (unsolicited_206_hits.clone(), partial_206_hits.clone());
                let (in_flight, max_seen) = (in_flight.clone(), max_seen.clone());
                thread::spawn(move || {
                    let current = in_flight.fetch_add(1, Ordering::SeqCst) + 1;
                    max_seen.fetch_max(current, Ordering::SeqCst);
                    // In flight until its answer begins: counted to the end of this thread, a request whose answer the
                    // client had read whole (its slot already free) still counted while the next one came in, and the
                    // server saw one more at once than the client ever sent.
                    let answered = std::sync::Once::new();
                    let answering = || answered.call_once(|| _ = in_flight.fetch_sub(1, Ordering::SeqCst));
                    let _ = serve(
                        stream,
                        &files,
                        &behaviour,
                        &cut,
                        &cut_hits,
                        &path_hits,
                        &range_hits,
                        &unsolicited_206_hits,
                        &partial_206_hits,
                        &seen,
                        &answering,
                    );
                    answering();
                    if !behaviour.linger.is_zero() {
                        thread::sleep(behaviour.linger);
                    }
                });
            }
        });
        TestServer { port, requests, max_in_flight }
    }

    pub fn url(&self, path: &str) -> String {
        format!("http://127.0.0.1:{}{path}", self.port)
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    /// Each request's head, lowercased.
    pub fn requests(&self) -> Vec<String> {
        self.requests.lock().unwrap().clone()
    }

    /// The highest number of requests the server handled at the same time: each from its connection until its answer
    /// begins, a time inside the one the client holds it for, so this never counts more than the client sent at once.
    pub fn max_in_flight(&self) -> usize {
        self.max_in_flight.load(Ordering::SeqCst)
    }
}

#[allow(clippy::too_many_arguments)]
fn serve(
    mut stream: TcpStream,
    files: &Files,
    behaviour: &Behaviour,
    cut: &Mutex<HashSet<String>>,
    cut_hits: &Mutex<HashMap<String, usize>>,
    path_hits: &Mutex<HashMap<String, usize>>,
    range_hits: &Mutex<HashMap<usize, usize>>,
    unsolicited_206_hits: &AtomicUsize,
    partial_206_hits: &AtomicUsize,
    seen: &Mutex<Vec<String>>,
    answering: &dyn Fn(),
) -> std::io::Result<()> {
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut head = String::new();
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line)? == 0 || line == "\r\n" {
            break;
        }
        head.push_str(&line);
    }
    let head = head.to_lowercase();
    seen.lock().unwrap().push(head.clone());
    let range = head.lines().find_map(|l| l.strip_prefix("range: bytes=")).and_then(|r| {
        let (start, end) = r.trim().split_once('-')?;
        Some((start.parse::<usize>().ok()?, end.parse::<usize>().ok()))
    });
    if !behaviour.response_delay.is_zero() {
        thread::sleep(behaviour.response_delay);
    }
    if let Some((start, _)) = range {
        if let Some(delay) = behaviour.range_delay.get(&start) {
            if !delay.is_zero() {
                thread::sleep(*delay);
            }
        }
    }
    answering();

    // "get /path http/1.1"
    let path = head.split_whitespace().nth(1).unwrap_or("/").to_string();
    if let Some((_, hook)) = behaviour.on_path.iter().find(|(p, _)| p.to_lowercase() == path) {
        hook.call(&path);
    }
    let result = serve_response(
        &mut stream,
        &path,
        range,
        files,
        behaviour,
        cut,
        cut_hits,
        path_hits,
        range_hits,
        unsolicited_206_hits,
        partial_206_hits,
    );
    let _ = stream.flush();
    let _ = stream.shutdown(std::net::Shutdown::Both);
    drop(reader);
    drop(stream);
    if let Some((_, hook)) = behaviour.after_path.iter().find(|(p, _)| p.to_lowercase() == path) {
        hook.call(&path);
    }
    result
}

#[allow(clippy::too_many_arguments)]
fn serve_response(
    stream: &mut TcpStream,
    path: &str,
    range: Option<(usize, Option<usize>)>,
    files: &Files,
    behaviour: &Behaviour,
    cut: &Mutex<HashSet<String>>,
    cut_hits: &Mutex<HashMap<String, usize>>,
    path_hits: &Mutex<HashMap<String, usize>>,
    range_hits: &Mutex<HashMap<usize, usize>>,
    unsolicited_206_hits: &AtomicUsize,
    partial_206_hits: &AtomicUsize,
) -> std::io::Result<()> {
    let refused = behaviour.refuse_path.as_ref().is_some_and(|p| p.to_lowercase() == path);
    let path_status =
        behaviour.path_status.iter().find(|(p, _)| p.to_lowercase() == path).and_then(|(key, &(status, limit))| {
            let mut counts = path_hits.lock().unwrap();
            let hits = counts.entry(key.to_lowercase()).or_insert(0);
            *hits += 1;
            limit.is_none_or(|limit| *hits <= limit).then_some(status)
        });
    let status = behaviour.status.or(refused.then_some(403)).or(path_status);
    let body = match files {
        Files::One(body) => Some(body),
        Files::At(files) => files.get(path),
    };
    let (Some(body), None) = (body, status) else {
        let status = status.unwrap_or(404);
        return write!(stream, "HTTP/1.1 {status} Refused\r\ncontent-length: 0\r\nconnection: close\r\n\r\n");
    };
    if let Some((start, Some(_))) = range {
        if let Some(&(status, limit)) = behaviour.range_status.get(&start) {
            let mut counts = range_hits.lock().unwrap();
            let hits = counts.entry(start).or_insert(0);
            *hits += 1;
            if limit.is_none_or(|limit| *hits <= limit) {
                return write!(stream, "HTTP/1.1 {status} Refused\r\ncontent-length: 0\r\nconnection: close\r\n\r\n");
            }
        }
    }
    if let Some(status) = behaviour.bounded_range_status.filter(|_| range.is_some_and(|(_, end)| end.is_some())) {
        return write!(stream, "HTTP/1.1 {status} Refused\r\ncontent-length: 0\r\nconnection: close\r\n\r\n");
    }
    let range = range.filter(|(_, end)| !behaviour.ignore_range && !(behaviour.refuse_pieces && end.is_some()));
    let total = body.len();
    let end = range.and_then(|(_, end)| end).map_or(total, |end| (end + 1).min(total));
    let unsolicited_206 =
        range.is_none() && behaviour.unsolicited_206_path.as_ref().is_some_and(|p| p.to_lowercase() == path) && {
            let hits = unsolicited_206_hits.fetch_add(1, Ordering::SeqCst) + 1;
            behaviour.unsolicited_206_limit.is_none_or(|limit| hits <= limit)
        };
    let (status, start) = match range.map(|(start, _)| start) {
        Some(start) if start >= total => {
            return write!(
                stream,
                "HTTP/1.1 416 Range Not Satisfiable\r\ncontent-range: bytes */{total}\r\ncontent-length: 0\r\nconnection: close\r\n\r\n"
            );
        }
        Some(start) => ("206 Partial Content", start),
        None if unsolicited_206 => ("206 Partial Content", 0),
        None => ("200 OK", 0),
    };
    let is_206 = status.starts_with("206");
    let partial_206_len = if is_206 {
        behaviour.partial_206_len.filter(|_| {
            let hits = partial_206_hits.fetch_add(1, Ordering::SeqCst) + 1;
            behaviour.partial_206_limit.is_none_or(|limit| hits <= limit)
        })
    } else {
        None
    };
    let payload: std::borrow::Cow<'_, [u8]> = if is_206 {
        match partial_206_len {
            Some(n) if n <= end - start => std::borrow::Cow::Borrowed(&body[start..start + n]),
            Some(n) => {
                let mut extra = body[start..end].to_vec();
                extra.resize(n, 0);
                std::borrow::Cow::Owned(extra)
            }
            None => std::borrow::Cow::Borrowed(&body[start..end]),
        }
    } else {
        std::borrow::Cow::Borrowed(&body[start..end])
    };
    let chunked = (is_206 && behaviour.chunked_206) || (!is_206 && behaviour.chunked_200);
    let mut response = if chunked {
        format!("HTTP/1.1 {status}\r\ntransfer-encoding: chunked\r\nconnection: close\r\n")
    } else {
        format!("HTTP/1.1 {status}\r\ncontent-length: {}\r\nconnection: close\r\n", payload.len())
    };
    if is_206 {
        match &behaviour.content_range_override {
            Some(Some(value)) => response.push_str(&format!("content-range: {value}\r\n")),
            Some(None) => {}
            None => response.push_str(&format!("content-range: bytes {start}-{}/{total}\r\n", end.saturating_sub(1))),
        }
    }
    response.push_str("\r\n");
    stream.write_all(response.as_bytes())?;

    let path_cut =
        behaviour.path_cut_after.iter().find(|(p, _)| p.to_lowercase() == path).and_then(|(key, &(bytes, limit))| {
            let mut counts = cut_hits.lock().unwrap();
            let hits = counts.entry(key.to_lowercase()).or_insert(0);
            *hits += 1;
            limit.is_none_or(|limit| *hits <= limit).then_some(bytes)
        });
    let first = cut.lock().unwrap().insert(path.to_string());
    let limit = path_cut.or_else(|| first.then_some(behaviour.cut_first_after).flatten()).unwrap_or(usize::MAX);
    let mut sent = 0;
    for piece in payload.chunks(16 * 1024) {
        let piece = &piece[..piece.len().min(limit.saturating_sub(sent))];
        if piece.is_empty() {
            break;
        }
        if chunked {
            write!(stream, "{:x}\r\n", piece.len())?;
            stream.write_all(piece)?;
            stream.write_all(b"\r\n")?;
        } else {
            stream.write_all(piece)?;
        }
        sent += piece.len();
        if !behaviour.chunk_delay.is_zero() {
            thread::sleep(behaviour.chunk_delay);
        }
    }
    if chunked && sent == payload.len() {
        stream.write_all(b"0\r\n\r\n")?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;

    fn get(server: &TestServer, path: &str) -> String {
        let mut stream = TcpStream::connect(("127.0.0.1", server.port)).unwrap();
        write!(stream, "GET {path} HTTP/1.1\r\nhost: localhost\r\nconnection: close\r\n\r\n").unwrap();
        let mut answer = String::new();
        stream.read_to_string(&mut answer).unwrap();
        answer
    }

    #[test]
    fn requests_sent_one_after_another_are_never_counted_as_at_once() {
        // Each answer is read whole before the next request goes; the server's threads tidy up slowly
        let behaviour = Behaviour { linger: Duration::from_millis(150), ..Behaviour::default() };
        let server = TestServer::with_files(vec![("/a.txt".into(), b"hello".to_vec())], behaviour);
        for _ in 0..3 {
            assert!(get(&server, "/a.txt").ends_with("hello"));
        }
        assert_eq!(
            server.max_in_flight(),
            1,
            "a request is in flight until its answer begins, not until its thread ends"
        );
    }
}

/// One segment in a [`LiveHlsServer`] sliding window.
#[derive(Clone, Debug)]
pub struct LiveSegment {
    pub sequence: u64,
    pub duration_secs: f64,
    pub program_date_time: Option<String>,
    pub data: Vec<u8>,
}

/// Mutable state of a sliding-window live HLS server, controlled deterministically by tests (no sleeps).
#[derive(Clone, Default)]
pub struct LiveWindow {
    inner: Arc<Mutex<LiveWindowInner>>,
}

type LiveRequestHook = Arc<dyn Fn(&str, &LiveWindow) + Send + Sync>;

struct LiveWindowInner {
    max_segments: usize,
    segments: std::collections::VecDeque<LiveSegment>,
    endlist: bool,
    map: Option<(String, Vec<u8>)>,
    key: Option<(String, Vec<u8>, Option<String>)>,
    drm_key_line: Option<String>,
    on_request: Option<LiveRequestHook>,
}

impl Default for LiveWindowInner {
    fn default() -> Self {
        Self {
            max_segments: 8,
            segments: std::collections::VecDeque::new(),
            endlist: false,
            map: None,
            key: None,
            drm_key_line: None,
            on_request: None,
        }
    }
}

impl LiveWindow {
    pub fn new(max_segments: usize) -> Self {
        Self { inner: Arc::new(Mutex::new(LiveWindowInner { max_segments, ..LiveWindowInner::default() })) }
    }

    /// Appends a segment and evicts the oldest segments once the window exceeds `max_segments`.
    pub fn push(&self, segment: LiveSegment) {
        let mut inner = self.inner.lock().unwrap();
        inner.segments.push_back(segment);
        while inner.segments.len() > inner.max_segments {
            inner.segments.pop_front();
        }
    }

    /// Evicts the oldest segment from the sliding window immediately (simulating a segment rolling off).
    pub fn drop_oldest(&self) -> Option<LiveSegment> {
        self.inner.lock().unwrap().segments.pop_front()
    }

    pub fn set_endlist(&self, endlist: bool) {
        self.inner.lock().unwrap().endlist = endlist;
    }

    pub fn set_map(&self, path: impl Into<String>, data: Vec<u8>) {
        self.inner.lock().unwrap().map = Some((path.into(), data));
    }

    pub fn set_aes_key(&self, path: impl Into<String>, key: Vec<u8>, iv_hex: Option<String>) {
        self.inner.lock().unwrap().key = Some((path.into(), key, iv_hex));
    }

    pub fn set_drm_key_line(&self, line: impl Into<String>) {
        self.inner.lock().unwrap().drm_key_line = Some(line.into());
    }

    pub fn on_request(&self, hook: impl Fn(&str, &LiveWindow) + Send + Sync + 'static) {
        self.inner.lock().unwrap().on_request = Some(Arc::new(hook));
    }

    fn render_playlist(&self) -> String {
        let inner = self.inner.lock().unwrap();
        let seq = inner.segments.front().map_or(0, |s| s.sequence);
        let target = inner.segments.iter().map(|s| s.duration_secs.ceil() as u64).max().unwrap_or(4);
        let mut out =
            format!("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:{target}\n#EXT-X-MEDIA-SEQUENCE:{seq}\n");
        if let Some(ref drm) = inner.drm_key_line {
            out.push_str(drm);
            out.push('\n');
        } else if let Some((ref path, _, ref iv)) = inner.key {
            if let Some(iv) = iv {
                out.push_str(&format!("#EXT-X-KEY:METHOD=AES-128,URI=\"{path}\",IV={iv}\n"));
            } else {
                out.push_str(&format!("#EXT-X-KEY:METHOD=AES-128,URI=\"{path}\"\n"));
            }
        }
        if let Some((ref path, _)) = inner.map {
            out.push_str(&format!("#EXT-X-MAP:URI=\"{path}\"\n"));
        }
        for seg in &inner.segments {
            if let Some(ref pdt) = seg.program_date_time {
                out.push_str(&format!("#EXT-X-PROGRAM-DATE-TIME:{pdt}\n"));
            }
            out.push_str(&format!("#EXTINF:{:.3},\n/seg_{}.ts\n", seg.duration_secs, seg.sequence));
        }
        if inner.endlist {
            out.push_str("#EXT-X-ENDLIST\n");
        }
        out
    }

    fn resolve_path(&self, path: &str) -> Option<(&'static str, Vec<u8>)> {
        let inner = self.inner.lock().unwrap();
        if path == "/live.m3u8" {
            drop(inner);
            return Some(("application/vnd.apple.mpegurl", self.render_playlist().into_bytes()));
        }
        if let Some((ref map_path, ref data)) = inner.map {
            if path == map_path.to_lowercase() {
                return Some(("video/mp4", data.clone()));
            }
        }
        if let Some((ref key_path, ref data, _)) = inner.key {
            if path == key_path.to_lowercase() {
                return Some(("application/octet-stream", data.clone()));
            }
        }
        if let Some(rest) = path.strip_prefix("/seg_").and_then(|s| s.strip_suffix(".ts")) {
            if let Ok(seq) = rest.parse::<u64>() {
                if let Some(seg) = inner.segments.iter().find(|s| s.sequence == seq) {
                    return Some(("video/mp2t", seg.data.clone()));
                }
            }
        }
        None
    }
}

/// A local HTTP server serving a dynamic sliding-window live HLS stream at `/live.m3u8`.
pub struct LiveHlsServer {
    port: u16,
    window: LiveWindow,
    requests: Arc<Mutex<Vec<String>>>,
}

impl LiveHlsServer {
    pub fn start(window: LiveWindow) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let requests = Arc::new(Mutex::new(Vec::new()));
        let seen = requests.clone();
        let win = window.clone();
        thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { continue };
                let (seen, win) = (seen.clone(), win.clone());
                thread::spawn(move || {
                    let Ok(cloned) = stream.try_clone() else { return };
                    let mut reader = BufReader::new(cloned);
                    let mut head = String::new();
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                            break;
                        }
                        head.push_str(&line);
                    }
                    let head = head.to_lowercase();
                    seen.lock().unwrap().push(head.clone());
                    let path = head.split_whitespace().nth(1).unwrap_or("/").to_string();
                    let hook = win.inner.lock().unwrap().on_request.clone();
                    if let Some(hook) = hook {
                        hook(&path, &win);
                    }
                    match win.resolve_path(&path) {
                        Some((ct, body)) => {
                            let header = format!(
                                "HTTP/1.1 200 OK\r\ncontent-type: {ct}\r\ncontent-length: {}\r\nconnection: close\r\n\r\n",
                                body.len()
                            );
                            let _ = stream.write_all(header.as_bytes());
                            let _ = stream.write_all(&body);
                        }
                        None => {
                            let _ = write!(
                                stream,
                                "HTTP/1.1 404 Not Found\r\ncontent-length: 0\r\nconnection: close\r\n\r\n"
                            );
                        }
                    }
                    let _ = stream.flush();
                    let _ = stream.shutdown(std::net::Shutdown::Both);
                });
            }
        });
        Self { port, window, requests }
    }

    pub fn url(&self, path: &str) -> String {
        format!("http://127.0.0.1:{}{path}", self.port)
    }

    pub fn window(&self) -> &LiveWindow {
        &self.window
    }

    pub fn requests(&self) -> Vec<String> {
        self.requests.lock().unwrap().clone()
    }
}

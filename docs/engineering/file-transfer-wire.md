# File transfer wire contract

HTTP contract for transfer framing, streamed uploads and destination checks. See the [network stack ADR](adr/adr-network-stack.md) for engine selection.

## Goal

A receiver, given a sequence of files belonging to one folder send, lands them on its local filesystem at paths that **preserve the sender's intended folder structure** and **cannot escape the configured downloads root**, regardless of whether the sender is correct, buggy, or hostile. From the user's side: a folder dragged on one device appears with the same shape on the other. From the system's side: every byte that hits disk hit it through one sanitization gate and one canonical-realisation check, at different layers.

## Endpoint shape

Each Tether request in a transfer carries the sender’s `X-Tether-Fingerprint` header (64 lowercase hexadecimal digits). This is an identity claim for attribution on the LAN. Authentication is a separate concern. Each sender has at most one transfer in flight per receiver, so different senders can transfer concurrently using only their fingerprints as keys.

1. `POST /transfer-begin?totalFiles=N&totalBytes=B` declares a positive file count and a nonnegative byte total before the first upload. Omit `totalBytes` if any file size is unknown. Uploads start only after the receiver acknowledges the begin. If the receiver is already sending to that peer, it rejects the begin with `409 Conflict` and `{"error":"peer_busy"}`.
2. `POST /upload?name=…` streams one file or its remaining bytes after a [reconnect](#cancellation-and-reconnect). A standalone upload without the fingerprint saves a complete file without attributing it to a transfer.
3. `POST /transfer-end?sentFiles=N&cancelled=false` closes the transfer with the number of acknowledged uploads, including zero. A skipped file reduces this count. Cancelling the whole transfer sends `cancelled=true`. The receiver counts every committed file and flags a discrepancy with the acknowledged count as a connection loss.

Begin and end have empty bodies and return `200 OK` on success. Missing or invalid control fields and malformed fingerprints return `400 Bad Request`.

End is idempotent. The sender retries an unconfirmed end once, using the last known address if discovery has lost the peer. When present, the target in `X-Tether-Receiver` must match the receiver or the request gets `404 Not Found`. Each attempt has a two-second timeout. If both attempts fail, the sender keeps acknowledged files marked as delivered and preserves an explicit cancellation or reports a connection error. A lost connection can leave the receiver without an end.

### Cancellation and reconnect

While streaming an upload, the sender checks `POST /transfer-status` over a separate request every second, with a two-second timeout. The receiver returns `200 OK` with `{"received":N}` counting committed files. For the matching active `X-Tether-Upload`, the response also includes `X-Tether-Offset`, the number of bytes written for that file, which can be zero. Status checks leave the upload active. The sender uses this offset for progress and the upload response to confirm the save. A transfer that begins without tracking at the receiver remains untracked until the next `POST /transfer-begin`. On `204 No Content`, the sender stops polling for that upload and displays progress based on bytes copied locally.

Cancelling at the receiver aborts the current write and keeps all committed files. The receiver returns `409 Conflict` with `{"error":"receiver_cancelled"}` on status, upload and end requests until the next begin. The sender closes the source and stops the queue.

Each upload attempt and its status requests share a random signed 64-bit integer in `X-Tether-Upload`. A delayed reconnect request can only interrupt the matching write. Once a reconnect retires an attempt, the receiver rejects a delayed upload with that ID with `408 Request Timeout`.

Each side has its own 15-second reconnect window, starting when it detects the interruption. During a tracked upload the receiver enters reconnect after five seconds without upload progress or a status request for that attempt. On iOS, backgrounding the receiver starts its window for an unfinished transfer if one is not already running. Time in the background counts toward the deadline.

The sender detects interruption when the peer disappears, the upload breaks or a status check fails while progress stalls. The sender prefers the current address from discovery. While discovery is resolving, it can probe the last address used by this batch. The reconnect request names the expected peer in `X-Tether-Receiver`. The receiver verifies that fingerprint before changing any state. The sender requires the matching `X-Tether-Fingerprint` response header and a valid commit count before restoring a missing peer.

`POST /transfer-status?reconnect=true` retires the matching attempt and returns the committed file count together with `X-Tether-Offset`, the number of bytes retained for the unfinished file. The old attempt can no longer write once the receiver reports this offset. The sender treats an absent offset as zero.

- If the count matches the sender’s acknowledged count, the sender continues at the reported offset. It must fall between the starting offset of the interrupted attempt and the number of file bytes sent, within the known file size. The sender allows up to two automatic retries per file.
- One extra commit with zero offset means only the acknowledgement was lost. The sender advances to the next file.
- An inconsistent count or offset, an expired transfer or an exhausted retry limit stops the queue. A local read failure skips only the affected file.

At a positive offset the sender supplies a fresh `X-Tether-Upload`, the retired attempt ID in `X-Tether-Resume` and the confirmed byte count in `X-Tether-Offset`. The receiver appends to the same open destination only if the peer, retired attempt, relative path, offset and full size (including unknown size) match. At zero the sender omits both resume headers and sends the full file. Cancellation or timeout discards the partial destination.

### Upload

The sender supplies, per request:

- The **relative POSIX path** of the file inside the send, in the `name` query parameter. The value must be percent-encoded per RFC 3986. The receiver decodes `%XX` sequences before applying path safety checks and preserves literal `+` characters. For a flat single-file send this is the leaf name (`photo.jpg`); for a folder send it is the path within the chosen folder using `/` separators (`Vacation/2024/IMG_001.jpg`).
- The **file bytes** as the raw request body (`application/octet-stream`), streamed — no buffering on either side.
- `Content-Length` equal to the remaining byte count when the sender knows the size. Omit it for streams of unknown size.

The receiver responds:

- `200 OK` with `{"savedPath": "<receiver path or content URI>"}` on success.
- `400 Bad Request` with `{"error":"invalid_relative_path"}` when the `name` parameter is missing, empty, or rejected by [path sanitization](#path-sanitization).
- `400 Bad Request` with `{"error":"invalid_upload_resume"}` for malformed or incomplete resume headers or a total size exceeding the signed 64-bit range.
- `408 Request Timeout` with `{"error":"transfer_expired"}` when a tracked upload loses its transfer or a resume request does not match the retained file. A regular status check also returns this while the receiver awaits reconnect.
- `500 Internal Server Error` with `{"error":"<message>"}` on storage failure (disk full, canonical-realisation rejection, short write).

The receiver does **not** accept a request without a usable `name`. Tether is pre-MVP, no compat surface — silent fallbacks here would only hide bugs.

## Path sanitization

Sanitization is a **two-layer boundary**, with each layer answering a different question. The two are not duplicates of one rule — each catches a class the other cannot.

### Layer 1 — lexical, in the route handler

Before the receiver opens the request body, it runs the raw `name` parameter through a pure-Kotlin sanitizer in `commonMain`. The sanitizer either returns a canonicalised POSIX relative path or signals rejection. The route maps rejection to `400 Bad Request` and never opens the body or the destination file.

Rules the sanitizer enforces:

- **Empty input** rejects.
- **Absolute paths** reject — leading `/`, leading `\`, or Windows drive-letter prefix (`C:`, `C:/foo`, `C:foo`).
- **Traversal segments** reject — any segment equal to `.` or `..` after URL-decoding and after splitting on both `/` and `\`. A segment of `...` or `....` is a literal name, allowed.
- **URL-encoded traversal** rejects after a single explicit decode pass — `%2e%2e`, `..%2f`, `%2e%2e%2f` all collapse to forms the previous rules catch.
- **Malformed UTF-8** in the decoded byte sequence rejects rather than substituting replacement characters. Silent substitution would let an attacker hide bytes from the segment checks via overlong encodings.
- **Embedded separators after decode** are part of the structure, not part of a segment — `\` is normalised to `/`, then empty segments (produced by runs of `/`, a leading `/`, or a trailing `/`) reject. The rejection is not a recovery step: the sender supplied an ambiguous or absolute-looking path and must fix it.
- **NUL byte** in any segment rejects.
- **Unicode and emoji** in segment names are allowed. Tether protects against traversal, not against expressive filenames.

The sanitizer lives in `commonMain` so the sender can pre-validate before hitting the network — a sender that knows its own path is invalid should fail loudly at compose time, not by getting a 400. Reuse, not duplication: the receiver always re-runs the check, regardless of whether the sender ran it.

### Layer 2 — canonical realisation, in the storage seam

Resolve each sanitised path under the save location recorded for the transfer. For a provider tree, descend from the granted folder one segment at a time. For filesystem destinations, the path the OS opens must remain inside the downloads root after resolution. Check for the following cases.

- **Symlinks inside the root pointing outside** it. Lexical sanitization sees only the string; only OS-level path realisation resolves the symlink.
- **Case-folding collisions** on case-insensitive volumes (macOS HFS+/APFS default, Windows). Whether two strings name the same entry is a filesystem property, not a string property.
- **Platform-specific path normalisation** that turns a string into a different entry than the lexical reading would suggest.

A failure here surfaces as an I/O error from the storage seam, mapped to `500` by the route handler, and the partial file is removed on the failure path. The check runs **before** the first byte hits the destination — opening for write after realisation, not before.

## Storage seam

The receiver records the current save location when a known peer begins a transfer. Changing the setting affects subsequent transfers. An upload outside a tracked transfer uses the current location. Each upload keeps the same storage through commit or abort.

Desktop and Apple share the file reservation and cleanup algorithm. Before reserving a file, the storage creates the default folder if missing. A deleted user-selected folder is recreated at its original path if the parent still resolves to its recorded location. Android uses MediaStore by default and a persisted document tree grant for a user-selected folder.

Responsibilities owned by the seam:

- **Resolve** a sanitised relative path to a handle carrying the reserved path or content URI and the list of parent directories created during the call. Resolution atomically creates an empty placeholder file at the destination before returning, so two concurrent uploads for the same leaf name are guaranteed distinct paths. The handle scopes all subsequent operations; callers hold it until commit or abort.
- **Enforce** containment within the downloads root before reserving a destination.
- **Stream** the request body into the destination — no full buffering. Detect and surface short writes.
- **Commit** the file as visible to the user on success, **abort** on failure: delete the partial destination file and remove only the empty parent directories the handle owns.

Responsibilities owned by the route handler, not the seam:

- HTTP status mapping.
- Lexical sanitization (Layer 1 above).
- Tracking the active-transfer scope through the transfer-activity tracker.

## Cross-cutting concerns

- **Streaming, not buffering.** A sender that pipes a 50 GiB file streams it through. The route handler holds one fixed-size copy buffer and the storage layer holds whatever its sink requires. No multipart framing, no JSON header frame in the body — the wire is `?name=` plus raw octet-stream specifically so the streaming property is preserved across both Ktor CIO JVM and whatever engine ends up on Apple post-TLS ([`adr-network-stack.md`](adr/adr-network-stack.md)).
- **Authority and trust.** The receiver enforces path safety for every peer. See the [HTTP server threat model](../security/threat-model.md#http-server-the-most-underestimated-surface).
- **Failure visibility.** `400` and `500` both carry a JSON body with a stable `error` key. The sender surfaces the message to the user verbatim only on `500`; `invalid_relative_path` is a programmer error and surfaces as a generic "couldn't send <file>" — a user dragging a folder shouldn't read about path traversal.
- **Observability.** The route logs the sanitised relative path on success and the rejection reason on `400`; the raw pre-sanitisation string is not logged (avoids logging hostile input verbatim).

## Rejected alternatives

For each, the reason it was rejected — short, because none was close.

- **Dedicated `X-Tether-Relative-Path` HTTP header.** Adjacent in shape to the chosen design but introduces a parallel metadata channel for no gain — the existing `?name=` already carries filename metadata, widening its semantics to "relative path" is a one-word change in the contract description. Reduces wire-shape diversity to debug across four platforms.
- **Path as URL segments (`POST /upload/{percent-encoded-path}`).** Forces every sender platform to percent-encode `/` inside the path, with per-platform encoding quirks. Higher integration risk than query parameter for no expressive gain.
- **`multipart/form-data` with a `relativePath` text part and a `file` binary part.** Standards-friendly but adds a multipart parser on the hot path of every file transfer, against the streaming-not-buffering invariant. Multipart parsing differences between the engines in play across `adr-network-stack.md` are exactly the kind of cross-platform surface this contract is trying to keep small.
- **Custom framing inside the body (length-prefixed JSON header, then bytes).** Defeats curl- and Wireshark-level debuggability for no scope this doc covers. Listed for completeness — the rejection is the rule.

## What this doc does *not* commit to

- Pre-flight negotiation of available space or a full file manifest.
- The MediaStore-side shape of the storage seam on Android.
- Resuming a file after its transfer has ended.
- The Ktor engine carrying these routes — owned by [`adr-network-stack.md`](adr/adr-network-stack.md). The contract above must remain expressible on every engine that ADR allows.

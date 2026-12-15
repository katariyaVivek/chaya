//! Why a download stopped, in words a person can act on. Ported from the phone's `DownloadError`: raw
//! network or file-system text is never shown, every failure is sorted into one of these first.

use serde::{Deserialize, Serialize};

use crate::links::Platform;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", content = "status", rename_all = "snake_case")]
pub enum DownloadError {
    /// The connection dropped, timed out, or the site could not be reached.
    Network,
    /// The server answered with an error status.
    Http(u16),
    /// The site refused the download again after its address was looked up.
    RefusedAgain,
    /// The lookup could not replace the address, and the old address was refused.
    OldAddressRefused,
    /// The disk filled up.
    StorageFull,
    /// The file could not be written (no permission, a folder that is gone).
    CantWrite,
    /// The server said the file was complete before it was.
    Incomplete,
    /// Picture and sound arrived, but could not be put together into one file.
    CouldNotJoin,
    /// A stream arrived, but could not be copied into an MP4.
    CouldNotConvert,
    /// A stream's playlist could not be read, or a piece of it not decrypted.
    UnreadableStream,
    /// A stream protected with DRM, which only the site's own player can open.
    Protected,
    /// An account the site shows only to signed-in people, listed without the person's sign-in.
    SignInNeeded(Platform),
    /// An account listed with the person's sign-in, which the site no longer accepts.
    SignInAgain(Platform),
    /// A private account the person does not follow.
    PrivateAccount,
    /// An account that does not exist, or was removed.
    NoSuchAccount,
    /// An account with nothing posted that Chaya can save.
    NothingToSave,
    /// An account that could not be listed, for no reason the engine could tell.
    CouldNotList,
}

/// Structured error code and parameters serialized across IPC for UI localization.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct DownloadErrorInfo {
    pub code: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<u16>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub site: Option<&'static str>,
}

impl DownloadError {
    /// Structured variant code and parameters for UI localization, independent of English prose.
    pub fn info(self) -> DownloadErrorInfo {
        let plain = |code| DownloadErrorInfo { code, status: None, site: None };
        match self {
            DownloadError::Network => plain("network"),
            DownloadError::Http(code @ (401 | 403 | 410)) => {
                DownloadErrorInfo { code: "http_expired", status: Some(code), site: None }
            }
            DownloadError::Http(404) => DownloadErrorInfo { code: "http_not_found", status: Some(404), site: None },
            DownloadError::Http(429) => DownloadErrorInfo { code: "http_rate_limited", status: Some(429), site: None },
            DownloadError::Http(code @ 500..=599) => {
                DownloadErrorInfo { code: "http_server", status: Some(code), site: None }
            }
            DownloadError::Http(code) => DownloadErrorInfo { code: "http_other", status: Some(code), site: None },
            DownloadError::RefusedAgain => plain("refused_again"),
            DownloadError::OldAddressRefused => plain("old_address_refused"),
            DownloadError::StorageFull => plain("storage_full"),
            DownloadError::CantWrite => plain("cant_write"),
            DownloadError::Incomplete => plain("incomplete"),
            DownloadError::CouldNotJoin => plain("could_not_join"),
            DownloadError::CouldNotConvert => plain("could_not_convert"),
            DownloadError::UnreadableStream => plain("unreadable_stream"),
            DownloadError::Protected => plain("protected"),
            DownloadError::SignInNeeded(site) => {
                DownloadErrorInfo { code: "sign_in_needed", status: None, site: Some(site.display_name()) }
            }
            DownloadError::SignInAgain(site) => {
                DownloadErrorInfo { code: "sign_in_again", status: None, site: Some(site.display_name()) }
            }
            DownloadError::PrivateAccount => plain("private_account"),
            DownloadError::NoSuchAccount => plain("no_such_account"),
            DownloadError::NothingToSave => plain("nothing_to_save"),
            DownloadError::CouldNotList => plain("could_not_list"),
        }
    }

    pub fn message(self) -> String {
        match self {
            DownloadError::Network => "The connection was lost. Check your network and try again.".into(),
            DownloadError::Http(401 | 403 | 410) => {
                "The site refused the download. Its address may have expired.".into()
            }
            DownloadError::RefusedAgain => "The site refused the download again.".into(),
            DownloadError::OldAddressRefused => {
                "Chaya couldn't look up the link again. The site refused the old address.".into()
            }
            DownloadError::Http(404) => "The site no longer has this file.".into(),
            DownloadError::Http(429) => "The site is asking for fewer downloads. Try again in a while.".into(),
            DownloadError::Http(500..=599) => "The site had a problem. Try again in a while.".into(),
            DownloadError::Http(code) => format!("The download failed (HTTP {code})."),
            DownloadError::StorageFull => "There isn't enough space on the disk. Free up space and try again.".into(),
            DownloadError::CantWrite => {
                "Chaya couldn't write the file to its folder. Check folder access and try again.".into()
            }
            DownloadError::Incomplete => "The download ended before the whole file arrived.".into(),
            DownloadError::CouldNotJoin => "Chaya couldn't join the picture and sound into one file.".into(),
            DownloadError::CouldNotConvert => "Chaya couldn't save the stream as a file.".into(),
            DownloadError::UnreadableStream => "Chaya couldn't read this stream.".into(),
            DownloadError::Protected => "This stream is protected, so it can't be saved.".into(),
            DownloadError::SignInNeeded(site) => {
                let site = site.display_name();
                format!(
                    "{site} shows this account only to signed-in people. Sign in to {site} in Chaya's browser, then save \
                     it with your sign-in."
                )
            }
            DownloadError::SignInAgain(site) => {
                format!("{} wants you to sign in again in Chaya's browser.", site.display_name())
            }
            DownloadError::PrivateAccount => "This account is private, and you don't follow it.".into(),
            DownloadError::NoSuchAccount => "This account doesn't exist, or was removed.".into(),
            DownloadError::NothingToSave => "There was nothing to save.".into(),
            DownloadError::CouldNotList => "Chaya couldn't list this account.".into(),
        }
    }

    /// Whether Retry can help as things stand. An expired address can: Retry looks the link up again first.
    pub fn retryable(self) -> bool {
        !matches!(
            self,
            DownloadError::Http(404)
                | DownloadError::Protected
                | DownloadError::SignInNeeded(_)
                | DownloadError::PrivateAccount
                | DownloadError::NoSuchAccount
                | DownloadError::NothingToSave
        )
    }

    pub fn refused(self) -> bool {
        matches!(self, DownloadError::Http(401 | 403))
    }

    /// Whether the download's address may have expired, so Retry should look the link up again.
    pub fn address_expired(self) -> bool {
        matches!(self, DownloadError::Http(401 | 403 | 410))
    }

    pub fn from_io(error: &std::io::Error) -> DownloadError {
        // ENOSPC on Linux, ERROR_DISK_FULL and ERROR_HANDLE_DISK_FULL on Windows.
        if matches!(error.raw_os_error(), Some(28 | 39 | 112)) || error.kind() == std::io::ErrorKind::StorageFull {
            return DownloadError::StorageFull;
        }
        DownloadError::CantWrite
    }

    pub fn from_http(error: &reqwest::Error) -> DownloadError {
        match error.status() {
            Some(status) => DownloadError::Http(status.as_u16()),
            None => DownloadError::Network,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn statuses_are_explained_and_only_hopeless_ones_lose_retry() {
        assert!(DownloadError::Http(403).message().contains("expired"));
        assert!(DownloadError::Http(403).retryable() && DownloadError::Http(403).address_expired());
        assert!(!DownloadError::Http(404).retryable());
        assert!(DownloadError::Http(503).retryable() && !DownloadError::Http(503).address_expired());
        assert_eq!(DownloadError::Http(418).message(), "The download failed (HTTP 418).");
        assert!(DownloadError::StorageFull.retryable());
        assert!(DownloadError::CantWrite.retryable());
        assert_eq!(
            DownloadError::StorageFull.message(),
            "There isn't enough space on the disk. Free up space and try again."
        );
        assert_eq!(
            DownloadError::CantWrite.message(),
            "Chaya couldn't write the file to its folder. Check folder access and try again."
        );
        assert!(DownloadError::Network.retryable());
        assert!(!DownloadError::Protected.retryable(), "a protected stream stays protected");
        assert!(!DownloadError::SignInNeeded(Platform::Instagram).retryable(), "the same listing finds the same");
        assert!(DownloadError::SignInAgain(Platform::Instagram).retryable(), "once signed in again, it lists");
        assert!(!DownloadError::PrivateAccount.retryable() && DownloadError::CouldNotList.retryable());
    }

    #[test]
    fn a_full_disk_is_told_apart_from_other_write_failures() {
        assert_eq!(DownloadError::from_io(&std::io::Error::from_raw_os_error(28)), DownloadError::StorageFull);
        assert_eq!(DownloadError::from_io(&std::io::Error::from_raw_os_error(112)), DownloadError::StorageFull);
        let denied = std::io::Error::from(std::io::ErrorKind::PermissionDenied);
        assert_eq!(DownloadError::from_io(&denied), DownloadError::CantWrite);
    }

    #[test]
    fn every_message_is_a_sentence_without_raw_text() {
        for error in [
            DownloadError::Network,
            DownloadError::Http(403),
            DownloadError::OldAddressRefused,
            DownloadError::Http(404),
            DownloadError::Http(429),
            DownloadError::Http(502),
            DownloadError::StorageFull,
            DownloadError::CantWrite,
            DownloadError::Incomplete,
            DownloadError::CouldNotJoin,
            DownloadError::CouldNotConvert,
            DownloadError::UnreadableStream,
            DownloadError::Protected,
            DownloadError::SignInNeeded(Platform::Instagram),
            DownloadError::SignInAgain(Platform::X),
            DownloadError::PrivateAccount,
            DownloadError::NoSuchAccount,
            DownloadError::NothingToSave,
            DownloadError::CouldNotList,
        ] {
            let message = error.message();
            assert!(message.ends_with('.') && !message.contains('—'), "{error:?}: {message}");
        }
    }

    #[test]
    fn every_variant_serializes_structured_error_info_and_parameters() {
        let http_other = serde_json::to_value(DownloadError::Http(418).info()).unwrap();
        assert_eq!(http_other, serde_json::json!({"code": "http_other", "status": 418}));

        let http_403 = serde_json::to_value(DownloadError::Http(403).info()).unwrap();
        assert_eq!(http_403, serde_json::json!({"code": "http_expired", "status": 403}));

        let sign_in = serde_json::to_value(DownloadError::SignInNeeded(Platform::Instagram).info()).unwrap();
        assert_eq!(sign_in, serde_json::json!({"code": "sign_in_needed", "site": "Instagram"}));

        let sign_in_again = serde_json::to_value(DownloadError::SignInAgain(Platform::X).info()).unwrap();
        assert_eq!(sign_in_again, serde_json::json!({"code": "sign_in_again", "site": "X"}));

        let cases = [
            (DownloadError::Network, "network"),
            (DownloadError::Http(404), "http_not_found"),
            (DownloadError::Http(429), "http_rate_limited"),
            (DownloadError::Http(503), "http_server"),
            (DownloadError::RefusedAgain, "refused_again"),
            (DownloadError::OldAddressRefused, "old_address_refused"),
            (DownloadError::StorageFull, "storage_full"),
            (DownloadError::CantWrite, "cant_write"),
            (DownloadError::Incomplete, "incomplete"),
            (DownloadError::CouldNotJoin, "could_not_join"),
            (DownloadError::CouldNotConvert, "could_not_convert"),
            (DownloadError::UnreadableStream, "unreadable_stream"),
            (DownloadError::Protected, "protected"),
            (DownloadError::PrivateAccount, "private_account"),
            (DownloadError::NoSuchAccount, "no_such_account"),
            (DownloadError::NothingToSave, "nothing_to_save"),
            (DownloadError::CouldNotList, "could_not_list"),
        ];
        for (error, expected_code) in cases {
            let json = serde_json::to_value(error.info()).unwrap();
            assert_eq!(json["code"], expected_code, "{error:?}");
        }
    }
}

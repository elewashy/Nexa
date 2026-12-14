#![forbid(unsafe_code)]

//! Pure-Rust core library for Nexa's content-blocking engine.
//!
//! All FFI and memory-mapping code lives strictly in `nexa-native-jni`.

pub mod cosmetic_parser;
pub mod domain_constraint;
pub mod engine;
pub mod glob;
pub mod hash;
pub mod list_parser;
pub mod network_parser;
pub mod psl_db;
pub mod remove_params;
pub mod snapshot;
pub mod types;

/// Current ABI/engine protocol version shared with Kotlin.
pub const ENGINE_ABI_VERSION: u32 = 1;

#[cfg(test)]
mod tests {
    use super::engine::{Decision, EngineView, RegexCache, EMPTY_COSMETIC_PAYLOAD};
    use super::list_parser::{classify_rule, normalize_rule, RuleKindCode};
    use super::snapshot::{read_snapshot_aligned, validate_snapshot, write_snapshot, EngineBuilder};
    use super::types::request_type;
    use std::io::Cursor;

    fn build_snapshot(lines: &[&str], trusted: bool) -> rkyv::util::AlignedVec<16> {
        let mut builder = EngineBuilder::new();
        let text = lines.join("\n");
        builder
            .add_reader(Cursor::new(text), trusted, Some("test"), None)
            .unwrap();
        let data = builder.build(None).unwrap();
        let mut buf = Vec::new();
        write_snapshot(&data, "test-key", &mut buf).unwrap();
        read_snapshot_aligned(Cursor::new(buf)).unwrap()
    }

    #[test]
    fn network_matching_precedence_and_options() {
        let snap = build_snapshot(
            &[
                "||ads.example.com^",
                "||cdn.com^",
                "@@||cdn.com/jquery.js",
                "||imp.com^$important",
                "@@||imp.com^",
                "||widgets.com^$third-party",
                "||api.com/track$method=post",
                "/AdServe/$match-case",
                "/^https?:\\/\\/[a-z]{8,15}\\.com\\/ad\\/[0-9]+\\.js/",
                "||bad.com^$script",
                "||bad.com^$script,badfilter",
                "||googletagmanager.com/gtm.js$script,redirect=googletagmanager_gtm.js",
            ],
            true,
        );
        let archived = validate_snapshot(&snap, "test-key").unwrap().unwrap();
        let cache = RegexCache::new();
        let eng = EngineView::new(archived, &cache);

        assert!(eng
            .match_request(
                "https://x.ads.example.com/a.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(!eng
            .match_request(
                "https://notads.example.com/a.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert_eq!(
            eng.match_request(
                "https://cdn.com/jquery.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .decision,
            Decision::Allow
        );
        assert!(eng
            .match_request(
                "https://imp.com/a.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(eng
            .match_request(
                "https://widgets.com/w.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(!eng
            .match_request(
                "https://cdn.widgets.com/w.js",
                request_type::SCRIPT,
                0,
                Some("www.widgets.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(eng
            .match_request(
                "https://api.com/track",
                request_type::XHR,
                0,
                Some("site.com"),
                0,
                "POST"
            )
            .should_block());
        assert!(!eng
            .match_request(
                "https://api.com/track",
                request_type::XHR,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(eng
            .match_request(
                "https://x.com/AdServe/1.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(!eng
            .match_request(
                "https://x.com/adserve/1.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(eng
            .match_request(
                "https://abcdefghij.com/ad/123.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        assert!(!eng
            .match_request(
                "https://bad.com/a.js",
                request_type::SCRIPT,
                0,
                Some("site.com"),
                0,
                "GET"
            )
            .should_block());
        let redir = eng.match_request(
            "https://www.googletagmanager.com/gtm.js?id=1",
            request_type::SCRIPT,
            0,
            Some("site.com"),
            0,
            "GET",
        );
        assert_eq!(redir.decision, Decision::Redirect);
        assert_eq!(redir.redirect_name(), Some("googletagmanager_gtm.js"));
    }

    #[test]
    fn cosmetics_scriptlets_removeparam_csp_and_snapshot_corruption() {
        let snap = build_snapshot(
            &[
                "site.com##.promo",
                "sub.site.com#@#.promo",
                "##.ad-slot",
                "##div[data-ad]",
                "embedder.com>>##+js(nowoif)",
                "site.com##+js(set, ads.enabled, false)",
                "@@||none.com^$elemhide",
                "$removeparam=utm_source",
                "||site.com^$csp=script-src 'self'",
            ],
            true,
        );
        let archived = validate_snapshot(&snap, "test-key").unwrap().unwrap();
        let cache = RegexCache::new();
        let eng = EngineView::new(archived, &cache);

        let payload = eng.cosmetic_payload("https://www.site.com/", None, true);
        assert!(payload.contains(".promo{display:none!important}"));
        assert!(payload.contains("div[data-ad]{display:none!important}"));
        assert!(payload.contains("set-constant"));
        assert!(payload.contains("\"csp\":[\"script-src 'self'\"]"));
        assert!(!eng
            .cosmetic_payload("https://sub.site.com/", None, true)
            .contains(".promo{"));
        assert_eq!(
            eng.cosmetic_payload("https://none.com/", None, true),
            EMPTY_COSMETIC_PAYLOAD
        );
        assert!(eng
            .cosmetic_payload(
                "https://player.cdn.net/e/1",
                Some("https://www.embedder.com/"),
                true
            )
            .contains("no-window-open-if"));
        assert!(eng
            .generic_css("https://x.com/", None, ".ad-slot .other")
            .contains(".ad-slot{display:none!important}"));
        assert_eq!(
            eng.remove_params("https://news.com/a?utm_source=x&id=1#top")
                .as_deref(),
            Some("https://news.com/a?id=1#top")
        );

        // Corrupt / wrong key checks.
        assert!(validate_snapshot(&snap, "wrong-key").unwrap().is_none());
        let truncated = &snap[..snap.len() / 2];
        assert!(validate_snapshot(truncated, "test-key").is_err());
    }

    #[test]
    fn rule_syntax_classification_and_normalization() {
        assert_eq!(classify_rule("||ads.example^", false), RuleKindCode::Block);
        assert_eq!(
            classify_rule("||ads.example^$important", false),
            RuleKindCode::ImportantBlock
        );
        assert_eq!(classify_rule("@@||ads.example^", false), RuleKindCode::Allow);
        assert_eq!(
            classify_rule("example.com##+js(trusted-set-cookie, a, b)", false),
            RuleKindCode::RequiresTrust
        );
        assert_eq!(
            classify_rule("example.com##+js(trusted-set-cookie, a, b)", true),
            RuleKindCode::Scriptlet
        );
        assert_eq!(
            normalize_rule("ads.example.com", false).as_deref(),
            Some("||ads.example.com^")
        );
        assert_eq!(
            normalize_rule("example.com##.banner", true).as_deref(),
            Some("example.com#@#.banner")
        );
    }
}

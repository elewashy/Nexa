//! Bitflag definitions and static uBO/AdGuard resource/scriptlet catalogs.

pub mod request_type {
    pub const DOCUMENT: u32 = 1;
    pub const SUBDOCUMENT: u32 = 1 << 1;
    pub const STYLESHEET: u32 = 1 << 2;
    pub const SCRIPT: u32 = 1 << 3;
    pub const IMAGE: u32 = 1 << 4;
    pub const FONT: u32 = 1 << 5;
    pub const MEDIA: u32 = 1 << 6;
    pub const OBJECT: u32 = 1 << 7;
    pub const XHR: u32 = 1 << 8;
    pub const PING: u32 = 1 << 9;
    pub const WEBSOCKET: u32 = 1 << 10;
    pub const OTHER: u32 = 1 << 11;
    pub const POPUP: u32 = 1 << 12;

    pub const DEFAULT_TYPES: u32 = SUBDOCUMENT
        | STYLESHEET
        | SCRIPT
        | IMAGE
        | FONT
        | MEDIA
        | OBJECT
        | XHR
        | PING
        | WEBSOCKET
        | OTHER;

    pub const ALL: u32 = DEFAULT_TYPES | DOCUMENT | POPUP;

    pub fn from_option(name: &str) -> u32 {
        match name {
            "document" | "doc" => DOCUMENT,
            "subdocument" | "frame" => SUBDOCUMENT,
            "stylesheet" | "css" => STYLESHEET,
            "script" => SCRIPT,
            "image" => IMAGE,
            "font" => FONT,
            "media" => MEDIA,
            "object" | "object-subrequest" => OBJECT,
            "xmlhttprequest" | "xhr" => XHR,
            "ping" | "beacon" => PING,
            "websocket" => WEBSOCKET,
            "other" => OTHER,
            "popup" | "popunder" => POPUP,
            _ => 0,
        }
    }
}

pub mod page_option {
    pub const DOCUMENT: u32 = 1;
    pub const ELEMHIDE: u32 = 1 << 1;
    pub const GENERICHIDE: u32 = 1 << 2;
    pub const SPECIFICHIDE: u32 = 1 << 3;
    pub const GENERICBLOCK: u32 = 1 << 4;
    pub const JSINJECT: u32 = 1 << 5;
    pub const URLBLOCK: u32 = 1 << 6;

    pub const DISABLE_NETWORK: u32 = DOCUMENT | URLBLOCK;
    pub const SCRIPTLET_DISABLING: u32 = DOCUMENT | JSINJECT | ELEMHIDE | SPECIFICHIDE;
}

pub mod method {
    pub const GET: u32 = 1;
    pub const POST: u32 = 1 << 1;
    pub const PUT: u32 = 1 << 2;
    pub const DELETE: u32 = 1 << 3;
    pub const HEAD: u32 = 1 << 4;
    pub const OPTIONS: u32 = 1 << 5;
    pub const PATCH: u32 = 1 << 6;
    pub const CONNECT: u32 = 1 << 7;
    pub const TRACE: u32 = 1 << 8;
    pub const ALL: u32 = (1 << 9) - 1;

    pub fn from_name(name: &str) -> u32 {
        if name.eq_ignore_ascii_case("get") {
            GET
        } else if name.eq_ignore_ascii_case("post") {
            POST
        } else if name.eq_ignore_ascii_case("put") {
            PUT
        } else if name.eq_ignore_ascii_case("delete") {
            DELETE
        } else if name.eq_ignore_ascii_case("head") {
            HEAD
        } else if name.eq_ignore_ascii_case("options") {
            OPTIONS
        } else if name.eq_ignore_ascii_case("patch") {
            PATCH
        } else if name.eq_ignore_ascii_case("connect") {
            CONNECT
        } else if name.eq_ignore_ascii_case("trace") {
            TRACE
        } else {
            0
        }
    }
}

pub mod filter_flags {
    pub const EXCEPTION: u32 = 1;
    pub const IMPORTANT: u32 = 1 << 1;
    pub const MATCH_CASE: u32 = 1 << 2;
    pub const THIRD_PARTY: u32 = 1 << 3;
    pub const FIRST_PARTY: u32 = 1 << 4;
    pub const STRICT_THIRD_PARTY: u32 = 1 << 5;
    pub const STRICT_FIRST_PARTY: u32 = 1 << 6;
    pub const HOST_ANCHOR: u32 = 1 << 7;
    pub const LEFT_ANCHOR: u32 = 1 << 8;
    pub const RIGHT_ANCHOR: u32 = 1 << 9;
    pub const REGEX: u32 = 1 << 10;
    pub const REDIRECT_BLOCKING: u32 = 1 << 11;
    pub const REDIRECT_RULE: u32 = 1 << 12;
    pub const PURE_HOSTNAME: u32 = 1 << 13;
    pub const REMOVEPARAM: u32 = 1 << 14;
    pub const CSP: u32 = 1 << 15;

    pub const MODIFIER_MASK: u32 = REMOVEPARAM | CSP;
    pub const PARTY_MASK: u32 =
        THIRD_PARTY | FIRST_PARTY | STRICT_THIRD_PARTY | STRICT_FIRST_PARTY;
}

/// Canonical redirect resources matching `RedirectResources.kt`.
pub mod redirect_resources {
    pub const NONE: &str = "none";
    pub const ANY_EXCEPTION: &str = "*";
    pub const NO_REDIRECT_ID: u16 = u16::MAX;
    pub const NONE_REDIRECT_ID: u16 = u16::MAX - 1;
    pub const ANY_REDIRECT_ID: u16 = u16::MAX - 2;

    /// Order is shared with Kotlin's `RedirectResources.CANONICAL_NAMES` so packed JNI
    /// results carry a `u16` index instead of copying strings across JNI on every redirect.
    pub const CANONICAL: &[&str] = &[
        "noop.js",
        "noop.txt",
        "noop.html",
        "noop.css",
        "noop.json",
        "empty",
        "1x1.gif",
        "2x2.png",
        "3x2.png",
        "32x32.png",
        "noop-0.1s.mp3",
        "noop-0.5s.mp3",
        "noop-1s.mp4",
        "noop-vast2.xml",
        "noop-vast3.xml",
        "noop-vast4.xml",
        "noop-vmap1.xml",
        "google-ima.js",
        "googletagmanager_gtm.js",
        "googletagservices_gpt.js",
        "google-analytics_analytics.js",
        "google-analytics_ga.js",
        "googlesyndication_adsbygoogle.js",
        "amazon_apstag.js",
        "scorecardresearch_beacon.js",
        "fingerprint2.js",
        "nobab.js",
        "nobab2.js",
        "nofab.js",
        "noeval.js",
        "noeval-silent.js",
        "prebid-ads.js",
        "popads.js",
        "chartbeat.js",
        "outbrain-widget.js",
        "addthis_widget.js",
        "adthrive_abd.js",
        "amazon_ads.js",
        "ampproject_v0.js",
        "doubleclick_instream_ad_status.js",
        "fingerprint3.js",
        "google-analytics_cx_api.js",
        "google-analytics_inpage_linkid.js",
        "hd-main.js",
        "nitropay_ads.js",
        "popads-dummy.js",
        "sensors-analytics.js",
    ];

    pub fn canonical_name(name: &str) -> Option<&'static str> {
        if name == NONE {
            return Some(NONE);
        }
        if let Some(&c) = CANONICAL.iter().find(|&&c| c == name) {
            return Some(c);
        }
        match name {
            "noopjs" | "blank-js" => Some("noop.js"),
            "nooptext" | "blank-text" => Some("noop.txt"),
            "noopframe" | "blank-html" => Some("noop.html"),
            "noopcss" | "blank-css" => Some("noop.css"),
            "noopjson" => Some("noop.json"),
            "1x1-transparent.gif" | "blank-gif" => Some("1x1.gif"),
            "2x2-transparent.png" | "blank-png" => Some("2x2.png"),
            "3x2-transparent.png" => Some("3x2.png"),
            "32x32-transparent.png" => Some("32x32.png"),
            "noopmp3-0.1s" | "blank-mp3" => Some("noop-0.1s.mp3"),
            "noopmp4-1s" | "blank-mp4" => Some("noop-1s.mp4"),
            "noopvast-2.0" => Some("noop-vast2.xml"),
            "noopvast-3.0" | "noop-vast3.xml" => Some("noop-vast3.xml"),
            "noopvast-4.0" => Some("noop-vast4.xml"),
            "noopvmap-1.0" | "noop-vmap1.0.xml" => Some("noop-vmap1.xml"),
            "google-ima3" => Some("google-ima.js"),
            "googletagmanager.com/gtm.js" => Some("googletagmanager_gtm.js"),
            "googletagservices.com/gpt.js" | "googletagservices_gpt" => {
                Some("googletagservices_gpt.js")
            }
            "google-analytics.com/analytics.js" | "googletagmanager_gtag.js" => {
                Some("google-analytics_analytics.js")
            }
            "google-analytics.com/ga.js" => Some("google-analytics_ga.js"),
            "googlesyndication.com/adsbygoogle.js" => Some("googlesyndication_adsbygoogle.js"),
            "amazon-adsystem.com/aax2/amzn_ads.js" => Some("amazon_ads.js"),
            "amazon-adsystem.com/aax2/apstag.js" => Some("amazon_apstag.js"),
            "addthis.com/addthis_widget.js" => Some("addthis_widget.js"),
            "ampproject.org/v0.js" => Some("ampproject_v0.js"),
            "doubleclick.net/instream/ad_status.js" => Some("doubleclick_instream_ad_status.js"),
            "google-analytics.com/cx/api.js" => Some("google-analytics_cx_api.js"),
            "google-analytics.com/inpage_linkid.js" => Some("google-analytics_inpage_linkid.js"),
            "scorecardresearch.com/beacon.js" => Some("scorecardresearch_beacon.js"),
            "bab-defuser.js" => Some("nobab.js"),
            "fuckadblock.js-3.2.0" => Some("nofab.js"),
            "silent-noeval.js" => Some("noeval-silent.js"),
            "popads.net.js" => Some("popads.js"),
            "static.chartbeat.com/chartbeat.js" => Some("chartbeat.js"),
            "widgets.outbrain.com/outbrain.js" => Some("outbrain-widget.js"),
            _ => None,
        }
    }

    pub fn id_of(canonical: &str) -> u16 {
        if canonical == NONE {
            return NONE_REDIRECT_ID;
        }
        if canonical == ANY_EXCEPTION {
            return ANY_REDIRECT_ID;
        }
        CANONICAL
            .iter()
            .position(|&c| c == canonical)
            .map(|i| i as u16)
            .unwrap_or(NO_REDIRECT_ID)
    }

    pub fn by_id(id: u16) -> Option<&'static str> {
        if id == NONE_REDIRECT_ID {
            Some(NONE)
        } else if id == ANY_REDIRECT_ID {
            Some(ANY_EXCEPTION)
        } else {
            CANONICAL.get(id as usize).copied()
        }
    }
}

/// Scriptlet catalog matching `ScriptletCatalog.kt`.
pub mod scriptlet_catalog {
    struct Entry {
        name: &'static str,
        trusted: bool,
        aliases: &'static [&'static str],
    }

    const ENTRIES: &[Entry] = &[
        Entry { name: "set-constant", trusted: false, aliases: &["set", "set-constant.js"] },
        Entry { name: "trusted-set-constant", trusted: true, aliases: &["trusted-set"] },
        Entry { name: "abort-on-property-read", trusted: false, aliases: &["aopr"] },
        Entry { name: "abort-on-property-write", trusted: false, aliases: &["aopw"] },
        Entry {
            name: "abort-current-script",
            trusted: false,
            aliases: &["acs", "abort-current-inline-script", "acis"],
        },
        Entry { name: "abort-on-stack-trace", trusted: false, aliases: &["aost"] },
        Entry {
            name: "no-window-open-if",
            trusted: false,
            aliases: &["nowoif", "prevent-window-open", "window.open-defuser"],
        },
        Entry {
            name: "no-setTimeout-if",
            trusted: false,
            aliases: &["nostif", "prevent-setTimeout", "setTimeout-defuser"],
        },
        Entry {
            name: "no-setInterval-if",
            trusted: false,
            aliases: &["nosiif", "prevent-setInterval", "setInterval-defuser"],
        },
        Entry {
            name: "no-requestAnimationFrame-if",
            trusted: false,
            aliases: &["norafif", "prevent-requestAnimationFrame"],
        },
        Entry {
            name: "adjust-setTimeout",
            trusted: false,
            aliases: &["nano-stb", "nano-setTimeout-booster"],
        },
        Entry {
            name: "adjust-setInterval",
            trusted: false,
            aliases: &["nano-sib", "nano-setInterval-booster"],
        },
        Entry {
            name: "addEventListener-defuser",
            trusted: false,
            aliases: &["aeld", "prevent-addEventListener"],
        },
        Entry { name: "no-fetch-if", trusted: false, aliases: &["prevent-fetch"] },
        Entry { name: "trusted-prevent-fetch", trusted: true, aliases: &[] },
        Entry { name: "no-xhr-if", trusted: false, aliases: &["prevent-xhr"] },
        Entry { name: "trusted-prevent-xhr", trusted: true, aliases: &[] },
        Entry { name: "noeval-if", trusted: false, aliases: &["prevent-eval-if"] },
        Entry { name: "noeval", trusted: false, aliases: &["silent-noeval"] },
        Entry { name: "json-prune", trusted: false, aliases: &[] },
        Entry { name: "json-prune-fetch-response", trusted: false, aliases: &[] },
        Entry { name: "json-prune-xhr-response", trusted: false, aliases: &[] },
        Entry { name: "xml-prune", trusted: false, aliases: &[] },
        Entry { name: "m3u-prune", trusted: false, aliases: &[] },
        Entry { name: "mpegdash-prune", trusted: false, aliases: &[] },
        Entry { name: "json-edit", trusted: false, aliases: &[] },
        Entry { name: "trusted-json-edit", trusted: true, aliases: &[] },
        Entry { name: "json-edit-fetch-response", trusted: false, aliases: &[] },
        Entry { name: "trusted-json-edit-fetch-response", trusted: true, aliases: &[] },
        Entry { name: "json-edit-xhr-response", trusted: false, aliases: &[] },
        Entry { name: "trusted-json-edit-xhr-response", trusted: true, aliases: &[] },
        Entry { name: "json-edit-fetch-request", trusted: false, aliases: &[] },
        Entry { name: "trusted-json-edit-fetch-request", trusted: true, aliases: &[] },
        Entry { name: "json-edit-xhr-request", trusted: false, aliases: &[] },
        Entry { name: "trusted-json-edit-xhr-request", trusted: true, aliases: &[] },
        Entry { name: "jsonl-edit-fetch-response", trusted: false, aliases: &[] },
        Entry { name: "trusted-jsonl-edit-fetch-response", trusted: true, aliases: &[] },
        Entry { name: "jsonl-edit-xhr-response", trusted: false, aliases: &[] },
        Entry { name: "trusted-jsonl-edit-xhr-response", trusted: true, aliases: &[] },
        Entry { name: "edit-inbound-object", trusted: false, aliases: &[] },
        Entry { name: "trusted-edit-inbound-object", trusted: true, aliases: &[] },
        Entry { name: "edit-outbound-object", trusted: false, aliases: &[] },
        Entry { name: "trusted-edit-outbound-object", trusted: true, aliases: &[] },
        Entry { name: "edit-object-on-setter", trusted: false, aliases: &[] },
        Entry { name: "trusted-edit-object-on-setter", trusted: true, aliases: &[] },
        Entry { name: "remove-node-text", trusted: false, aliases: &["rmnt"] },
        Entry {
            name: "replace-node-text",
            trusted: true,
            aliases: &["rpnt", "trusted-replace-node-text", "trusted-rpnt"],
        },
        Entry { name: "remove-attr", trusted: false, aliases: &["ra"] },
        Entry { name: "remove-class", trusted: false, aliases: &["rc"] },
        Entry { name: "set-attr", trusted: false, aliases: &[] },
        Entry { name: "trusted-set-attr", trusted: true, aliases: &[] },
        Entry { name: "set-cookie", trusted: false, aliases: &[] },
        Entry { name: "trusted-set-cookie", trusted: true, aliases: &[] },
        Entry { name: "trusted-set-cookie-reload", trusted: true, aliases: &[] },
        Entry { name: "remove-cookie", trusted: false, aliases: &["cookie-remover"] },
        Entry { name: "set-local-storage-item", trusted: false, aliases: &[] },
        Entry { name: "set-session-storage-item", trusted: false, aliases: &[] },
        Entry { name: "trusted-set-local-storage-item", trusted: true, aliases: &[] },
        Entry { name: "trusted-set-session-storage-item", trusted: true, aliases: &[] },
        Entry { name: "nowebrtc", trusted: false, aliases: &[] },
        Entry { name: "href-sanitizer", trusted: false, aliases: &[] },
        Entry { name: "refresh-defuser", trusted: false, aliases: &["prevent-refresh"] },
        Entry { name: "disable-newtab-links", trusted: false, aliases: &[] },
        Entry { name: "bab-defuser", trusted: false, aliases: &["nobab"] },
        Entry { name: "fuckadblock-defuser", trusted: false, aliases: &["nofab"] },
        Entry { name: "popads-dummy", trusted: false, aliases: &[] },
        Entry {
            name: "trusted-replace-fetch-response",
            trusted: true,
            aliases: &["trusted-rpfr"],
        },
        Entry {
            name: "trusted-replace-xhr-response",
            trusted: true,
            aliases: &["trusted-rpxr"],
        },
        Entry { name: "trusted-replace-argument", trusted: true, aliases: &[] },
        Entry { name: "trusted-replace-outbound-text", trusted: true, aliases: &[] },
        Entry { name: "trusted-click-element", trusted: true, aliases: &[] },
        Entry { name: "trusted-create-html", trusted: true, aliases: &[] },
        Entry { name: "trusted-prevent-dom-bypass", trusted: true, aliases: &[] },
        Entry { name: "trusted-suppress-native-method", trusted: true, aliases: &[] },
        Entry { name: "trusted-override-element-method", trusted: true, aliases: &[] },
        Entry { name: "spoof-css", trusted: false, aliases: &[] },
        Entry { name: "prevent-innerHTML", trusted: false, aliases: &[] },
        Entry { name: "prevent-navigation", trusted: false, aliases: &[] },
        Entry { name: "window-close-if", trusted: false, aliases: &["close-window"] },
        Entry { name: "alert-buster", trusted: false, aliases: &[] },
        Entry { name: "prevent-canvas", trusted: false, aliases: &[] },
        Entry { name: "prevent-clipboard-write", trusted: false, aliases: &[] },
        Entry { name: "proxy-apply-config", trusted: false, aliases: &[] },
        Entry { name: "popads.net", trusted: false, aliases: &[] },
        Entry { name: "fingerprint2", trusted: false, aliases: &[] },
        Entry { name: "multiup", trusted: false, aliases: &[] },
    ];

    fn find_entry(name: &str) -> Option<&'static Entry> {
        ENTRIES
            .iter()
            .find(|e| e.name == name || e.aliases.contains(&name))
    }

    pub fn canonical_name(name: &str) -> &str {
        find_entry(name).map(|e| e.name).unwrap_or(name)
    }

    pub fn resolve(name: &str, trusted_source: bool) -> Option<&'static str> {
        let entry = find_entry(name)?;
        if entry.trusted && !trusted_source {
            return None;
        }
        Some(entry.name)
    }
}

use criterion::{black_box, criterion_group, criterion_main, Criterion};
use nexa_adblock_core::engine::{EngineView, RegexCache};
use nexa_adblock_core::snapshot::{validate_snapshot, write_snapshot, EngineBuilder};
use nexa_adblock_core::types::request_type;
use rkyv::util::AlignedVec;
use std::io::Cursor;

fn build_synthetic_corpus() -> String {
    let mut s = String::with_capacity(512 * 1024);
    s.push_str("! Synthetic realistic 15k-rule filter corpus\n");
    for i in 0..8_000 {
        s.push_str(&format!("||ad-net-{i}.tracker.example^\n"));
    }
    for i in 0..2_500 {
        s.push_str(&format!(
            "||cdn-{i}.ads.example/banner/*.js$script,third-party,domain=news{}.example|~safe.example\n",
            i % 50
        ));
    }
    for i in 0..500 {
        s.push_str(&format!(
            "||redir-{i}.ads.example^$script,redirect=noop.js\n"
        ));
    }
    for i in 0..1_500 {
        s.push_str(&format!("@@||allow-{i}.cdn.example^$script\n"));
    }
    for i in 0..1_200 {
        s.push_str(&format!("news{}.example##.promo-slot-{i}\n", i % 40));
    }
    for i in 0..800 {
        s.push_str(&format!("##.low-generic-ad-{i}\n"));
    }
    for i in 0..200 {
        s.push_str(&format!("##div[data-high-ad=\"{i}\"]\n"));
    }
    for i in 0..200 {
        s.push_str(&format!(
            "news{}.example##+js(set-constant, adFlag{i}, false)\n",
            i % 20
        ));
    }
    s.push_str("$removeparam=utm_source\n");
    s.push_str("$removeparam=/^fbclid=/\n");
    s.push_str("||news1.example^$csp=script-src 'self'\n");
    s
}

fn compile_aligned_snapshot(corpus: &str) -> AlignedVec<16> {
    let mut builder = EngineBuilder::new();
    builder
        .add_reader(Cursor::new(corpus.as_bytes()), true, Some("bench"), None)
        .unwrap();
    let data = builder.build(None).unwrap();
    let mut raw = Vec::new();
    write_snapshot(&data, "bench-key", &mut raw).unwrap();
    let mut aligned = AlignedVec::<16>::with_capacity(raw.len());
    aligned.extend_from_slice(&raw);
    aligned
}

fn bench_adblock(c: &mut Criterion) {
    let corpus = build_synthetic_corpus();
    let snapshot = compile_aligned_snapshot(&corpus);
    let archived = validate_snapshot(snapshot.as_slice(), "bench-key")
        .unwrap()
        .unwrap();
    let regexes = RegexCache::new();
    let view = EngineView::new(archived, &regexes);

    c.bench_function("compile_15k_rules", |b| {
        b.iter(|| {
            let mut builder = EngineBuilder::new();
            builder
                .add_reader(
                    Cursor::new(black_box(corpus.as_bytes())),
                    true,
                    Some("bench"),
                    None,
                )
                .unwrap();
            black_box(builder.build(None).unwrap())
        });
    });

    c.bench_function("snapshot_validate_rkyv_15k", |b| {
        b.iter(|| {
            let res = validate_snapshot(black_box(snapshot.as_slice()), "bench-key").unwrap();
            black_box(res.is_some())
        });
    });

    c.bench_function("match_request_no_match", |b| {
        b.iter(|| {
            black_box(view.match_request(
                black_box("https://static.news1.example/assets/app.bundle.js"),
                request_type::SCRIPT,
                0,
                Some("news1.example"),
                0,
                "GET",
            ))
        });
    });

    c.bench_function("match_request_pure_hostname_block", |b| {
        b.iter(|| {
            black_box(view.match_request(
                black_box("https://sub.ad-net-4321.tracker.example/pixel.js"),
                request_type::SCRIPT,
                0,
                Some("news1.example"),
                0,
                "GET",
            ))
        });
    });

    c.bench_function("match_request_redirect", |b| {
        b.iter(|| {
            black_box(view.match_request(
                black_box("https://redir-123.ads.example/sdk.js"),
                request_type::SCRIPT,
                0,
                Some("news1.example"),
                0,
                "GET",
            ))
        });
    });

    c.bench_function("cosmetic_payload_top_frame", |b| {
        b.iter(|| {
            black_box(view.cosmetic_payload(
                black_box("https://news1.example/article/42"),
                None,
                true,
            ))
        });
    });

    let mut tokens = String::new();
    for i in 0..256 {
        if i > 0 {
            tokens.push(' ');
        }
        if i % 32 == 0 {
            tokens.push_str(&format!(".low-generic-ad-{i}"));
        } else {
            tokens.push_str(&format!(".normal-cls-{i}"));
        }
    }
    c.bench_function("generic_css_256_tokens", |b| {
        b.iter(|| {
            black_box(view.generic_css(
                black_box("https://news1.example/article/42"),
                None,
                black_box(&tokens),
            ))
        });
    });
}

criterion_group!(benches, bench_adblock);
criterion_main!(benches);

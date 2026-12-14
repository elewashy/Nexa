package com.elewashy.nexa.feature.adblock.data.engine

import androidx.test.core.app.ApplicationProvider
import com.elewashy.nexa.feature.adblock.data.PublicSuffixDomainResolver
import com.elewashy.nexa.nativebridge.NexaNative
import okhttp3.OkHttp
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Exhaustive differential test verifying Rust's compact ASCII punycode Public Suffix List
 * (`psl_db.rs`) directly against OkHttp's actual [PublicSuffixDomainResolver] across
 * all 8 PSL exceptions, wildcards, IDN punycode rules, ICANN/private multi-label suffixes,
 * bare suffixes, IPs, and edge cases.
 */
@RunWith(RobolectricTestRunner::class)
class NativePslOkHttpParityTest {

    @Before
    fun initOkHttp() {
        OkHttp.initialize(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun `native PSL matches OkHttp PublicSuffixDomainResolver across all exceptions, wildcards, IDNs, and edge cases`() {
        assumeTrue("Host libnexa_native must be available", NexaNative.isAvailable)
        val hosts = listOf(
            // Standard ICANN & multi-label suffixes
            "com", "example.com", "www.example.com", "a.b.c.d.example.com",
            "co.uk", "bbc.co.uk", "news.bbc.co.uk", "org.uk", "gov.uk", "ac.uk", "ox.ac.uk",
            "com.au", "abc.com.au", "co.jp", "yahoo.co.jp", "com.br", "uol.com.br",
            "com.cn", "sina.com.cn", "net.nz", "co.za", "com.tw", "edu.au", "mil.uk",
            // Private suffixes (exact & wildcard)
            "github.io", "nexa.github.io", "sub.nexa.github.io",
            "blogspot.com", "myblog.blogspot.com", "a.myblog.blogspot.com",
            "s3.amazonaws.com", "bucket.s3.amazonaws.com", "a.bucket.s3.amazonaws.com",
            "cloudfront.net", "d1234.cloudfront.net",
            "herokuapp.com", "app.herokuapp.com",
            "pages.dev", "site.pages.dev", "workers.dev", "fn.workers.dev",
            "0emm.com", "foo.0emm.com", "bar.foo.0emm.com",
            "compute.amazonaws.com", "ec2.us-east-1.compute.amazonaws.com",
            "alces.network", "node.alces.network", "sub.node.alces.network",
            "advisor.ws", "foo.advisor.ws", "a.foo.advisor.ws",
            "firebaseapp.com", "my-app.firebaseapp.com",
            // All 8 Mozilla PSL exception rules + wildcard parents & siblings
            "ck", "foo.ck", "a.foo.ck", "www.ck", "sub.www.ck",
            "kawasaki.jp", "ward.kawasaki.jp", "sub.ward.kawasaki.jp", "city.kawasaki.jp", "a.city.kawasaki.jp",
            "kitakyushu.jp", "ward.kitakyushu.jp", "sub.ward.kitakyushu.jp", "city.kitakyushu.jp", "a.city.kitakyushu.jp",
            "kobe.jp", "ward.kobe.jp", "sub.ward.kobe.jp", "city.kobe.jp", "a.city.kobe.jp",
            "nagoya.jp", "ward.nagoya.jp", "sub.ward.nagoya.jp", "city.nagoya.jp", "a.city.nagoya.jp",
            "sapporo.jp", "ward.sapporo.jp", "sub.ward.sapporo.jp", "city.sapporo.jp", "a.city.sapporo.jp",
            "sendai.jp", "ward.sendai.jp", "sub.ward.sendai.jp", "city.sendai.jp", "a.city.sendai.jp",
            "yokohama.jp", "ward.yokohama.jp", "sub.ward.yokohama.jp", "city.yokohama.jp", "a.city.yokohama.jp",
            // Country-code wildcard rules
            "bd", "foo.bd", "sub.foo.bd",
            "kh", "foo.kh", "sub.foo.kh",
            "mm", "foo.mm", "sub.foo.mm",
            "np", "foo.np", "sub.foo.np",
            "pg", "foo.pg", "sub.foo.pg",
            "ye", "foo.ye", "sub.foo.ye",
            // IDN punycode public suffixes
            "xn--andy-ira.no", "foo.xn--andy-ira.no", "sub.foo.xn--andy-ira.no",
            "xn--aroport-bya.ci", "site.xn--aroport-bya.ci", "a.site.xn--aroport-bya.ci",
            "xn--p1ai", "site.xn--p1ai", "www.site.xn--p1ai",
            "xn--fiqs8s", "site.xn--fiqs8s", "sub.site.xn--fiqs8s",
            "xn--j1amh", "site.xn--j1amh", "sub.site.xn--j1amh",
            "xn--o3cw4h", "site.xn--o3cw4h", "sub.site.xn--o3cw4h",
            "xn--balsan-sdtirol-nsb.it", "a.xn--balsan-sdtirol-nsb.it", "b.a.xn--balsan-sdtirol-nsb.it",
            // Unlisted TLDs, single labels, IPs, edge cases
            "localhost", "intranet", "",
            "example", "ads.example", "sub.ads.example",
            "local", "printer.local", "a.printer.local",
            "127.0.0.1", "192.168.0.1", "[::1]",
        )
        // Run twice to exercise both cold binary-search and 2-slot thread-local cache hits
        repeat(2) { pass ->
            for (host in hosts) {
                val expected = PublicSuffixDomainResolver.registrableDomain(host)
                val actual = NexaNative.registrableDomain(host)
                assertEquals("PSL mismatch (pass=$pass) for host='$host'", expected, actual)
            }
        }
    }
}

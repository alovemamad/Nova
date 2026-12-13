package app.novavpn.domain.validation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputValidatorsTest {

    @Test
    fun `validateEndpoint accepts ipv4, ipv6, and domain endpoints`() {
        assertTrue(InputValidators.validateEndpoint("", allowEmpty = true).isValid)
        assertTrue(InputValidators.validateEndpoint("162.159.192.1:2408").isValid)
        assertTrue(InputValidators.validateEndpoint("[2606:4700:d0::a29f:c001]:2408").isValid)
        assertTrue(InputValidators.validateEndpoint("engage.cloudflareclient.com:2408").isValid)
    }

    @Test
    fun `validateEndpoint rejects malformed ports and shell characters`() {
        assertFalse(InputValidators.validateEndpoint("1.1.1.1").isValid)
        assertFalse(InputValidators.validateEndpoint("1.1.1.1:70000").isValid)
        assertFalse(InputValidators.validateEndpoint("1.1.1.1:443;whoami").isValid)
        assertFalse(InputValidators.validateEndpoint("", allowEmpty = false).isValid)
    }

    @Test
    fun `validateCidrOrIp checks prefix ranges`() {
        assertTrue(InputValidators.validateCidrOrIp("10.0.0.0/8").isValid)
        assertTrue(InputValidators.validateCidrOrIp("1.1.1.1").isValid)
        assertTrue(InputValidators.validateCidrOrIp("2001:db8::/32").isValid)
        assertFalse(InputValidators.validateCidrOrIp("10.0.0.0/33").isValid)
        assertFalse(InputValidators.validateCidrOrIp("999.1.1.1/24").isValid)
    }

    @Test
    fun `validateTorBridgeLine validates obfs4, webtunnel, and plain relay endpoints`() {
        val validObfs4 = "obfs4 192.0.2.1:443 AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA cert=abc123== iat-mode=0"
        val validWebtunnel = "Bridge webtunnel 198.51.100.2:443 BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB url=https://example.org/tunnel"
        assertTrue(InputValidators.validateTorBridgeLine(validObfs4).isValid)
        assertTrue(InputValidators.validateTorBridgeLine(validWebtunnel).isValid)
        assertTrue(InputValidators.validateTorBridgeLine("192.0.2.1:9001").isValid)
        assertTrue(InputValidators.validateTorBridgeLine("Bridge 192.0.2.1:9001 AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").isValid)
        assertFalse(InputValidators.validateTorBridgeLine("obfs4 192.0.2.1:443 SHORT cert=abc").isValid)
        assertFalse(InputValidators.validateTorBridgeLine("webtunnel 198.51.100.2:443 BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB").isValid)
    }

    @Test
    fun `parseAndValidateExtraArgs splits quoted args and blocks dangerous flags`() {
        val ok = InputValidators.parseAndValidateExtraArgs("--workers 4 --tag \"my node\"").getOrThrow()
        assertEquals(listOf("--workers", "4", "--tag", "my node"), ok)

        assertTrue(InputValidators.parseAndValidateExtraArgs("--exec /bin/sh").isFailure)
        assertTrue(InputValidators.parseAndValidateExtraArgs("--workers 2 | cat").isFailure)
        assertTrue(InputValidators.parseAndValidateExtraArgs("--tag \"unclosed").isFailure)
    }

    @Test
    fun `redactSensitiveForLog strips ANSI escapes and masks credentials, certs, and third-party IPs`() {
        val raw = "\u001B[32m[+] Connecting\u001B[0m cert=SECRETKEY123== via socks5://alice:s3cr3t@198.51.100.42:1080 and 127.0.0.1"
        val redacted = InputValidators.redactSensitiveForLog(raw)
        assertFalse(redacted.contains("\u001B"))
        assertFalse(redacted.contains("SECRETKEY123"))
        assertFalse(redacted.contains("alice:s3cr3t"))
        assertFalse(redacted.contains("100.42"))
        assertTrue(redacted.contains("[+] Connecting"))
        assertTrue(redacted.contains("cert=[REDACTED]"))
        assertTrue(redacted.contains("198.51.x.x"))
        assertTrue(redacted.contains("127.0.0.1"))
    }

    @Test
    fun `validateMasqueSni accepts valid DNS hostnames and optional empty while rejecting IPs, wildcards, and single labels`() {
        assertTrue(InputValidators.validateMasqueSni("chatgpt.com").isValid)
        assertTrue(InputValidators.validateMasqueSni("consumer-masque.cloudflareclient.com").isValid)
        assertTrue(InputValidators.validateMasqueSni("www.cloudflare.com").isValid)
        assertTrue(InputValidators.validateMasqueSni("", allowEmpty = true).isValid)
        assertFalse(InputValidators.validateMasqueSni("", allowEmpty = false).isValid)

        assertFalse(InputValidators.validateMasqueSni("1.1.1.1").isValid)
        assertFalse(InputValidators.validateMasqueSni("2606:4700:4700::1111").isValid)
        assertFalse(InputValidators.validateMasqueSni("*.cloudflare.com").isValid)
        assertFalse(InputValidators.validateMasqueSni("localhost").isValid)
        assertFalse(InputValidators.validateMasqueSni("chatgpt.com;id").isValid)
        assertFalse(InputValidators.validateMasqueSni("a".repeat(250) + ".com").isValid)
    }

    @Test
    fun `parseAndValidateSniFallbackList validates non-empty trimmed unique hostnames and rejects invalid lines`() {
        val parsed = InputValidators.parseAndValidateSniFallbackList(
            "  chatgpt.com  \n\nwww.cloudflare.com\nchatgpt.com\nconsumer-masque.cloudflareclient.com"
        ).getOrThrow()
        assertEquals(
            listOf("chatgpt.com", "www.cloudflare.com", "consumer-masque.cloudflareclient.com"),
            parsed
        )

        assertTrue(InputValidators.parseAndValidateSniFallbackList("   \n  ").isFailure)
        assertTrue(InputValidators.parseAndValidateSniFallbackList("chatgpt.com\n1.1.1.1").isFailure)
        assertTrue(InputValidators.parseAndValidateSniFallbackList("chatgpt.com\n*.bad.com").isFailure)
    }

    @Test
    fun `validateMasqueSni supports auto, base, and comma-separated lists and maps base in fallback list`() {
        assertTrue(InputValidators.validateMasqueSni("auto").isValid)
        assertTrue(InputValidators.validateMasqueSni("base").isValid)
        assertTrue(InputValidators.validateMasqueSni("chatgpt.com, base, www.cloudflare.com").isValid)
        assertFalse(InputValidators.validateMasqueSni("chatgpt.com, 1.1.1.1").isValid)

        assertEquals("a.com,b.com", InputValidators.normalizeMasqueSniList(" a.com , auto , b.com , a.com "))
        val mappedFallback = InputValidators.parseAndValidateSniFallbackList("base\nchatgpt.com").getOrThrow()
        assertEquals(listOf("www.cloudflare.com", "chatgpt.com"), mappedFallback)
    }

    @Test
    fun `normalizeExitCountry validates 2-letter codes and helper proxy URIs`() {
        assertEquals("DE", InputValidators.normalizeExitCountry(" de "))
        assertEquals("socks5://127.0.0.1:1080", InputValidators.normalizeExitCountry("  socks5://127.0.0.1:1080 "))
        assertEquals("http://127.0.0.1:8080", InputValidators.normalizeExitCountry("http://127.0.0.1:8080"))

        assertEquals("", InputValidators.normalizeExitCountry(""))
        assertEquals("", InputValidators.normalizeExitCountry("DEU"))
        assertEquals("", InputValidators.normalizeExitCountry("1D"))
        assertEquals("", InputValidators.normalizeExitCountry("ftp://127.0.0.1:21"))
        assertEquals("", InputValidators.normalizeExitCountry("socks5://127.0.0.1:99999"))
        assertEquals("", InputValidators.normalizeExitCountry("socks5://no-port"))
    }

    @Test
    fun `normalizeNat64 validates allowed countries, off, and 96-bit IPv6 prefixes`() {
        assertEquals("", InputValidators.normalizeNat64("  "))
        assertEquals("off", InputValidators.normalizeNat64(" OFF "))
        assertEquals("NL,GB", InputValidators.normalizeNat64("nl, xx, gb, nl"))
        assertEquals("2a00:1098:2b::/96", InputValidators.normalizeNat64(" 2a00:1098:2b::/96 "))

        assertEquals("", InputValidators.normalizeNat64("DE"))
        assertEquals("", InputValidators.normalizeNat64("2a00:1098:2b::/64"))
        assertEquals("", InputValidators.normalizeNat64("not-a-prefix/96"))
    }

    @Test
    fun `normalizeOpener accepts stun, quic-v2, off, and rejects unknown values`() {
        assertEquals("stun", InputValidators.normalizeOpener(" STUN "))
        assertEquals("quic-v2", InputValidators.normalizeOpener("quic-v2"))
        assertEquals("off", InputValidators.normalizeOpener("off"))
        assertEquals("", InputValidators.normalizeOpener(""))
        assertEquals("", InputValidators.normalizeOpener("tcp"))
    }
}

package com.gccwebos.android.portal

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.time.Instant

/** Formal backend wiring: Cognito SRP vector + read/write route mapping. */
class FormalBackendWiringTest {
    @Test fun cognitoConfigIsProductionTokyoPool() {
        assertEquals("ap-northeast-1", PortalCognitoConfig.REGION)
        assertEquals("ap-northeast-1_k52Oj4Qhc", PortalCognitoConfig.USER_POOL_ID)
        assertEquals("bdajqt4ifjkb5cfmlsn9emtv4", PortalCognitoConfig.MAIN_CLIENT_ID)
        assertEquals("https://cognito-idp.ap-northeast-1.amazonaws.com/", PortalCognitoConfig.ENDPOINT)
    }

    @Test fun srpSignatureMatchesIndependentVector() {
        // Vector computed independently (Python) from a synthetic server
        // side: S_client == S_server, then HKDF + HMAC claim.
        val smallA = BigInteger("11".repeat(32), 16)
        val largeA = BigInteger(
            "f2c4e7407ccfac452a7c7e1034e8388bf70b3aea30007fd146ae4c54b341d252f7752a43f24cd28368a96f455f9ee00eb4312863c2560b7162587cd2c962b588cae47a9ac339433f9fc7d3563c1abb952acc1e3dd565fc9ecde1ac7cc593627494abc14dbb2410bc3dc4a0cf5e6f2f7af643f1d2c888180b50375a28902031b3c7052284d5d32b9dd8ee35c6c0cb9ee52288bcbc52deb224c55391da65ec10e66f8c41cc7d0c12b7a75f171ada3cb4c21fba22c4ad59ad4685cd63080d92d959cc54fcda8022cb856ce27c6e2ae2c81f6f9fa8cad13cfb22dc202b650e14014498bf3afd56c95a8cf956c46e3aedb2f20b4d1d8ebf2e9ef26955e228142b1168b1bfd7383d403ccbb00d89ca6843e39b7a44d7741a063bd4edb9c054606f59c7416327aa574b2f6d910606d9677c5018d07e080cd342ac446d35fd481f7818c780deb9508aeba3483493e43c98c6885e09883b8feb7e903e16468e7a1fc3df0cc55c71d1b3e4b4574d40699be76bca7abdf7938cfb2068cacca3b49b35a49099", 16)
        val serverB = "c7f896e720c42839966cdcfd45833ade872f98fd38518c401a97f9e681c9bf295277b500a989054572de76d0ee5f06526443921448caaf70133c3ece4307a37c6732ee32f006750bd9e7182c8d2208c84923d23b647cbf085971e3321f766ed6e272ab80c891f1ba93db258ed752652ee5d440b5deeca8f2ff4112752a60db66ffea95790facdfc0e06a00370cfc76e745fe7e6ac1dde42625ab19ea06f547803fbb7ad19a4f421e892b28561383f144b0c56ac18cf8eb240e7f08f4065aa85b59d1eb88a621f7758676d53e3b2044432d3b340ab43f9222f5d0d075bb84372b79558344d52b7c3f58e1c67c0626c4a9de60838a61b8fdb7dab0893c8c1d976918de0edfc200db233a62099ea5c2844d0854e05def523659777a94c692fa80eea7732dfb96b349f46da0ed605ce464b7c49ea91898e1bb34213c7ba8bc56dcc90f2897629990896625181662d6fe794730eeca5acd0a9c900a0f1051e72dd4652299c513db8cd3501b49099972930f7a85a0332a1d8c2c7c0bb29e6fcbc3304c"
        val signature = CognitoSrp.signature("k52Oj4Qhc", "user-123", "Synthetic-Pass-1!",
            CognitoSrp.ClientKey(smallA, largeA), serverB,
            "a1b2c3d4e5f60718293a4b5c6d7e8f90",
            "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
            "Wed Dec 9 03:34:28 UTC 2026")
        assertEquals("r5x/Dct9xizfHgx6NbjgzltES5oZMN2pagK7O37cNrc=", signature)
        assertEquals("Wed Dec 9 03:34:28 UTC 2026",
            CognitoSrp.timestamp(Instant.parse("2026-12-09T03:34:28Z")))
    }

    @Test fun readMappingCoversFormalSurfaceAndFailsClosedOtherwise() {
        assertEquals("/api/read/v1/me/wallet", FormalBackend.mapRead("/api/portal/coins/wallet"))
        assertEquals("/api/read/v1/catalog/offers", FormalBackend.mapRead("/api/portal/catalog/offers"))
        assertEquals("/api/read/v1/recharge/offers", FormalBackend.mapRead("/api/portal/coins/recharge/offers"))
        assertEquals("/api/read/v1/me/commerce/orders?limit=20",
            FormalBackend.mapRead("/api/portal/commerce/orders?limit=20"))
        assertEquals("/api/read/v1/me/wallet/ledger?limit=20&afterOccurredAt=2026-01-02T00%3A00%3A00.000Z&afterEntryRef=entry-1",
            FormalBackend.mapRead("/api/portal/coins/wallet/ledger?limit=20&afterOccurredAt=2026-01-02T00%3A00%3A00.000Z&afterEntryRef=entry-1"))
        assertEquals("/api/read/v1/me/entitlements", FormalBackend.mapRead("/api/portal/resources/current/overview"))
        assertNull(FormalBackend.mapRead("/api/portal/security/current"))
        assertNull(FormalBackend.mapRead("/api/portal/resources/current/setup"))
        assertNull(FormalBackend.mapRead("/api/portal/coins/wallet?extra=1"))
        assertNull(FormalBackend.mapRead("/api/admin/accounts"))
    }

    @Test fun writeMappingCoversOnlyFormalMoneyWrites() {
        val quote = FormalBackend.mapWrite("/api/portal/commerce/checkout-preview",
            """{"offerRef":"offer-1"}""", null) { "fixture-key-0001" }!!
        assertEquals("/api/write/v1/me/checkout/quote", quote.path)
        assertEquals("quote-fixture-key-0001", quote.idempotencyKey)
        val confirm = FormalBackend.mapWrite("/api/portal/commerce/orders",
            """{"quoteRef":"quote-1"}""", "confirm-key-00000001")!!
        assertEquals("/api/write/v1/me/checkout/confirm", confirm.path)
        val recharge = FormalBackend.mapWrite("/api/portal/coins/recharge/orders",
            """{"offerRef":"offer-1","idempotencyKey":"recharge-key-0000001"}""", null)!!
        assertEquals("/api/write/v1/me/recharge/orders", recharge.path)
        assertEquals("recharge-key-0000001", recharge.idempotencyKey)
        assertEquals("""{"offerRef":"offer-1"}""", recharge.body)
        // The chosen method is forwarded; unknown methods / extra keys fail closed.
        for (method in listOf("alipay", "wechat_pay")) {
            val mapped = FormalBackend.mapWrite("/api/portal/coins/recharge/orders",
                """{"offerRef":"offer-1","idempotencyKey":"recharge-key-0000001","paymentMethod":"$method"}""", null)!!
            assertEquals("/api/write/v1/me/recharge/orders", mapped.path)
            assertEquals(method, JSONObject(mapped.body!!).getString("paymentMethod"))
            assertEquals("offer-1", JSONObject(mapped.body).getString("offerRef"))
        }
        assertNull(FormalBackend.mapWrite("/api/portal/coins/recharge/orders",
            """{"offerRef":"offer-1","idempotencyKey":"recharge-key-0000001","paymentMethod":"paypal"}""", null))
        assertNull(FormalBackend.mapWrite("/api/portal/coins/recharge/orders",
            """{"offerRef":"offer-1","idempotencyKey":"recharge-key-0000001","paymentMethod":1}""", null))
        assertNull(FormalBackend.mapWrite("/api/portal/coins/recharge/orders",
            """{"offerRef":"offer-1","idempotencyKey":"recharge-key-0000001","paymentMethod":"wechat_pay","extra":"x"}""", null))
        assertNull(FormalBackend.mapWrite("/api/portal/resources/current/setup",
            """{"idempotencyKey":"setup-key-000000001"}""", null))
        assertNull(FormalBackend.mapWrite("/api/portal/commerce/orders",
            """{"quoteRef":"quote-1","adsClick":"x"}""", "confirm-key-00000001"))
        assertNull(FormalBackend.mapWrite("/api/portal/registration", "{}", null))
    }

    @Test fun walletAndOverviewAdaptationsAreLosslessOrHonest() {
        val wallet = JSONObject(FormalBackend.adaptReadBody("/api/portal/coins/wallet",
            """{"wallet":{"status":"active","version":3},"balances":[
              {"coinType":"paid_coins","availableUnits":10,"heldUnits":2},
              {"coinType":"reward_coins","availableUnits":5,"heldUnits":0}]}"""))
            .getJSONObject("wallet")
        assertEquals(15L, wallet.getLong("spendableUnits"))
        assertEquals(2L, wallet.getLong("heldUnits"))
        assertEquals(10L, wallet.getJSONObject("balances").getLong("paidCoins"))
        assertEquals("none", JSONObject(FormalBackend.adaptReadBody(
            "/api/portal/resources/current/overview", """{"entitlements":[]}"""))
            .getJSONObject("resource").getString("state"))
        assertEquals("reconciliation_required", JSONObject(FormalBackend.adaptReadBody(
            "/api/portal/resources/current/overview", """{"entitlements":[{"status":"active"}]}"""))
            .getJSONObject("resource").getString("state"))
        val from = Instant.now().minusSeconds(86400)
        val until = Instant.now().plusSeconds(29 * 86400)
        val available = JSONObject(FormalBackend.adaptReadBody(
            "/api/portal/resources/current/overview",
            """{"entitlements":[{"id":"ent1","plan":"monthly","status":"active",
              "validFrom":"$from","validUntil":"$until","trafficLimitBytes":53687091200}]}"""))
            .getJSONObject("resource")
        assertEquals("available", available.getString("state"))
        assertTrue(available.getBoolean("setupAvailable"))
        assertTrue(Regex("resource_[a-f0-9]{64}").matches(available.getString("resourceRef")))
        // The adapted overview must satisfy the strict resource parser.
        assertTrue(PortalJson.resource(JSONObject().put("resource", available).toString())
            is Resource.Available)
    }

    @Test fun subscriptionDeliveryTranslationUsesCurrentUrlThenGenerate() {
        val withUrl = """{"items":[{"id":"req1","plan":"monthly","clientTarget":"clash",
          "subscriptionUrl":"https://sub.gccwebos.com/sub/a/abc"}]}"""
        val delivery = JSONObject(FormalBackend.subscriptionDeliveryFromRequests(withUrl)!!)
            .getJSONObject("delivery")
        assertEquals("subscription_url", delivery.getString("kind"))
        assertEquals("https://sub.gccwebos.com/sub/a/abc", delivery.getString("subscriptionUrl"))
        val noUrl = """{"items":[{"id":"req1","plan":"monthly","clientTarget":"clash"}]}"""
        assertNull(FormalBackend.subscriptionDeliveryFromRequests(noUrl))
        val generate = JSONObject(FormalBackend.subscriptionGenerateBody(noUrl)!!)
        assertEquals("monthly", generate.getString("planId"))
        assertEquals("clash", generate.getString("clientTarget"))
        assertNull(FormalBackend.subscriptionGenerateBody("""{"items":[]}"""))
        val generated = FormalBackend.subscriptionDeliveryFromGenerate(
            """{"request":{"id":"req1","subscriptionUrl":"https://sub.gccwebos.com/sub/a/xyz"}}""")
        assertEquals("https://sub.gccwebos.com/sub/a/xyz",
            JSONObject(generated!!).getJSONObject("delivery").getString("subscriptionUrl"))
    }

    @Test fun subscriptionDeliverySkipsIneligibleHistoricalRows() {
        // List is oldest-first with stored URLs on every row; the first
        // URL is a superseded link and must not win over the live one.
        val body = """{"items":[
          {"id":"old","plan":"monthly","clientTarget":"clash","status":"expired",
           "validUntil":"2020-01-01T00:00:00.000Z",
           "subscriptionUrl":"https://sub.flinkvpn.com/sub/a/old"},
          {"id":"newer","plan":"monthly","clientTarget":"clash","status":"delivered",
           "validUntil":"2999-01-01T00:00:00.000Z",
           "subscriptionUrl":"https://sub.flinkvpn.com/sub/a/newer"},
          {"id":"older","plan":"yearly","clientTarget":"clash","status":"issued",
           "validUntil":"2998-01-01T00:00:00.000Z",
           "subscriptionUrl":"https://sub.flinkvpn.com/sub/a/older"}]}"""
        val delivery = JSONObject(FormalBackend.subscriptionDeliveryFromRequests(body)!!)
            .getJSONObject("delivery")
        assertEquals("https://sub.flinkvpn.com/sub/a/newer",
            delivery.getString("subscriptionUrl"))
        val noUrl = """{"items":[
          {"id":"old","plan":"monthly","clientTarget":"clash","status":"revoked",
           "validUntil":"2999-01-01T00:00:00.000Z",
           "subscriptionUrl":"https://sub.flinkvpn.com/sub/a/old"}]}"""
        assertNull(FormalBackend.subscriptionDeliveryFromRequests(noUrl))
    }

    @Test fun referralProfileAdaptationPreservesPolicyAndAttribution() {
        val adapted = JSONObject(FormalBackend.adaptReadBody("/api/portal/referral/profile",
            """{"profile":{"eligible":true,"linkPath":"/r/${"A".repeat(32)}",
              "policy":{"policyRef":"p1","version":1,"effectiveAt":"2026-01-01T00:00:00.000Z",
              "rateBps":1000,"rounding":"floor","attributionDays":30,"confirmationDays":7},
              "attributionDays":30}}""")).getJSONObject("profile")
        assertEquals(30, adapted.getInt("attributionDays"))
        assertEquals("p1", adapted.getJSONObject("policy").getString("policyRef"))
        val absent = JSONObject(FormalBackend.adaptReadBody("/api/portal/referral/profile",
            """{"profile":{"eligible":true,"linkPath":null}}""")).getJSONObject("profile")
        assertTrue(absent.isNull("policy"))
        assertTrue(absent.isNull("attributionDays"))
    }

    @Test fun referralProfileAdaptationAcceptsFlatShape() {
        val flat = JSONObject(FormalBackend.adaptReadBody("/api/portal/referral/profile",
            """{"eligible":true,"linkPath":"/r/${"B".repeat(32)}","policy":null,"attributionDays":30}"""))
            .getJSONObject("profile")
        assertTrue(flat.getBoolean("eligible"))
        assertEquals("/r/" + "B".repeat(32), flat.getString("linkPath"))
        assertEquals(30, flat.getInt("attributionDays"))
        val generated = JSONObject(FormalBackend.adaptWriteBody("/api/portal/referral/link",
            """{"eligible":true,"linkPath":"/r/${"C".repeat(32)}","policy":null,"attributionDays":30}"""))
            .getJSONObject("profile")
        assertEquals("/r/" + "C".repeat(32), generated.getString("linkPath"))
    }

    @Test fun productionSubscriptionOriginsAcceptCurrentAndLegacyLinksOnly() {
        val policy = OriginPolicy("https://portal.gccwebos.com", productionSubscriptionOrigins)
        assertEquals("https://sub.flinkvpn.com/sub/a/abc.yaml",
            policy.subscription("https://sub.flinkvpn.com/sub/a/abc.yaml"))
        assertEquals("https://sub.gccwebos.com/sub/a/abc.yaml",
            policy.subscription("https://sub.gccwebos.com/sub/a/abc.yaml"))
        assertThrows(IllegalArgumentException::class.java) {
            policy.subscription("https://sub.example.com/sub/a/abc.yaml")
        }
    }
}

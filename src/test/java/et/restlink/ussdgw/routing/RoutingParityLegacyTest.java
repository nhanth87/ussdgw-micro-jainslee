package et.restlink.ussdgw.routing;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RoutingParityLegacyTest {

    @Test
    void noMatchReturnsEmptyForBlankAndUnknown() {
        ShortCodeRoutingService svc = new ShortCodeRoutingService();
        svc.put(new ShortCodeRule("*999#", RuleType.HTTP, "http://x/y", true));
        assertThat(svc.find("*000#")).isEmpty();
        assertThat(svc.find("")).isEmpty();
        assertThat(svc.find((String) null)).isEmpty();
        assertThat(svc.find("   ")).isEmpty();
    }

    @Test
    void disabledExactRuleIgnored() {
        ShortCodeRoutingService svc = new ShortCodeRoutingService();
        svc.put(new ShortCodeRule("*1#", RuleType.HTTP, "http://x/off", false));
        assertThat(svc.find("*1#")).isEmpty();
    }

    @Test
    void nonZeroInboundDoesNotBorrowAnotherNetworksRuleWithoutShared() {
        ShortCodeRoutingService svc = new ShortCodeRoutingService();
        svc.put(new ShortCodeRule("*1#", RuleType.HTTP, "http://net5", true, null, 5));
        assertThat(svc.find("*1#", null, 1, null)).isEmpty();
        assertThat(svc.find("*1#", null, 5, null)).get()
                .extracting(ShortCodeRule::asUrl).isEqualTo("http://net5");
    }

    @Test
    void sharedNetworkZeroRuleServesNonZeroInbound() {
        ShortCodeRoutingService svc = new ShortCodeRoutingService();
        svc.put(new ShortCodeRule("*1#", RuleType.HTTP, "http://shared", true, null, 0));
        assertThat(svc.find("*1#", null, 7, null)).get()
                .extracting(ShortCodeRule::asUrl).isEqualTo("http://shared");
    }

    @Test
    void tenantMismatchOnSameNetworkSkipped() {
        ShortCodeRoutingService svc = new ShortCodeRoutingService();
        svc.put(new ShortCodeRule("*1#", RuleType.HTTP, "http://tenantB", true, "tenantB", 1));
        assertThat(svc.find("*1#", null, 1, "tenantA")).isEmpty();
        assertThat(svc.find("*1#", null, 1, "tenantB")).get()
                .extracting(ShortCodeRule::asUrl).isEqualTo("http://tenantB");
    }

    @Test
    void markPrefixMatchesLongMultiStarDial() {
        ShortCodeRoutingService svc = new ShortCodeRoutingService();
        svc.put(new ShortCodeRule("*100*", RuleType.HTTP, "http://as/mark", true, null, 0, true));
        assertThat(svc.find("*100*1*2#")).isPresent()
                .get().extracting(ShortCodeRule::asUrl).isEqualTo("http://as/mark");
    }

    @Test
    void extractShortCodeHandlesSpacesAndHash() {
        assertThat(ShortCodeRoutingService.extractShortCode("  *123#  ")).isEqualTo("*123#");
        assertThat(ShortCodeRoutingService.extractShortCode("*123*1*2#")).isEqualTo("*123*1*2#");
    }

    @Test
    void putOverwritesSameKey() {
        ShortCodeRoutingService svc = new ShortCodeRoutingService();
        svc.put(new ShortCodeRule("*2#", RuleType.HTTP, "http://v1", true, null, 1));
        svc.put(new ShortCodeRule("*2#", RuleType.HTTP, "http://v2", true, null, 1));
        assertThat(svc.list()).hasSize(1);
        assertThat(svc.find("*2#", null, 1, null)).get()
                .extracting(ShortCodeRule::asUrl).isEqualTo("http://v2");
    }
}

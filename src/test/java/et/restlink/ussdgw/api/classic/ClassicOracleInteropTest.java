package et.restlink.ussdgw.api.classic;

import et.restlink.ussdgw.api.AsAction;
import et.restlink.ussdgw.api.AsRequest;
import et.restlink.ussdgw.api.AsResponse;
import et.restlink.ussdgw.api.UssdAlphabet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Interop with the XML library ASes for the old JBoss/WildFly gateway link against.
 *
 * <p>Every file under {@code classic-oracle/} was produced or checked by the real classic library,
 * not written by hand ({@code tools/classic-xml-oracle/}):
 * <ul>
 *   <li>{@code as-pristine/} — Restcomm ussdgateway {@code xml-3.0.0} (javolution, jSS7 3.0.1336);</li>
 *   <li>{@code as-fork/} — the 7.3.1 fork the Digicom WildFly gateway ran (Jackson XML);</li>
 *   <li>{@code gw/} — what this gateway sends; both libraries parse every one of them with the
 *       right type, appCntx, numeric localId, message type, DCS, text and MSISDN.</li>
 * </ul>
 * A change to {@link ClassicDialogXmlCodec} that alters a {@code gw/} golden must be re-checked
 * with the oracle (see the tool's README) before the golden is updated.
 */
class ClassicOracleInteropTest {
    private static final String CORR = "6f1c2a9e-3b7d-4c1e-9a2f-0d8e5b4c7a11";
    private static final String AMHARIC = "እንኳን ደህና መጡ\n1. ሂሳብ\n2. ጥቅል";
    private static final XmlMapper XML = new XmlMapper();

    private static String res(String path) throws IOException {
        try (InputStream in = ClassicOracleInteropTest.class.getResourceAsStream("/classic-oracle/" + path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // ---- what the gateway sends: byte-identical to the oracle-checked goldens ----

    @Test
    void gatewayBodiesAreTheOracleCheckedGoldens() throws IOException {
        AsRequest mo = new AsRequest("vs-1", CORR, "r-1", 0, "251911000001", "*804#", "*804#", 0)
                .withOriginated("*804#", "EXACT");
        AsRequest digit = new AsRequest("vs-1", CORR, "r-2", 2, "251911000001", "*804#", "1", 0);
        AsRequest special = new AsRequest("vs-1", CORR, "r-3", 0, "251911000001", "*101*1*2#",
                "*101*1*2#&<\"x\">", 0);
        assertThat(ClassicDialogXmlCodec.encodePull(mo)).isEqualTo(res("gw/gw-pull-mo.xml"));
        assertThat(ClassicDialogXmlCodec.encodePull(digit)).isEqualTo(res("gw/gw-pull-digit.xml"));
        assertThat(ClassicDialogXmlCodec.encodePull(special)).isEqualTo(res("gw/gw-pull-special.xml"));
        assertThat(ClassicDialogXmlCodec.encodeNiUserReply(CORR, "2")).isEqualTo(res("gw/gw-ni-continue.xml"));
        assertThat(ClassicDialogXmlCodec.encodeNiSnapshot(CORR, "1. A\n2. B", AsAction.CONTINUE, false))
                .isEqualTo(res("gw/gw-ni-menu-ack.xml"));
        assertThat(ClassicDialogXmlCodec.encodeNiSnapshot(CORR, "Thank you", AsAction.END, false))
                .isEqualTo(res("gw/gw-ni-end.xml"));
        assertThat(ClassicDialogXmlCodec.encodeNiSnapshot(CORR, "", AsAction.CONTINUE, true))
                .isEqualTo(res("gw/gw-ni-handshake.xml"));
        assertThat(ClassicDialogXmlCodec.encodeNiSnapshot(CORR, "", AsAction.ABORT, false))
                .isEqualTo(res("gw/gw-ni-abort.xml"));
        assertThat(ClassicDialogXmlCodec.encodeNiNotifyResponse(CORR)).isEqualTo(res("gw/gw-ni-notify-response.xml"));
    }

    /** The structural rules the classic library enforces, checked on every golden. */
    @ParameterizedTest
    @ValueSource(strings = {"gw-pull-mo", "gw-pull-digit", "gw-pull-special", "gw-ni-continue",
            "gw-ni-menu-ack", "gw-ni-end", "gw-ni-handshake", "gw-ni-abort", "gw-ni-notify-response"})
    void everyGatewayBodyKeepsTheClassicRules(String name) throws IOException {
        String body = res("gw/" + name + ".xml");
        JsonNode root = XML.readTree(body);
        assertThat(body).startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\" ?><dialog ");
        assertThat(root.get("type").asText()).isIn("Begin", "Continue", "End", "Abort");
        // the classic library splits appCntx on "_version": the bare name throws
        assertThat(root.get("appCntx").asText()).isEqualTo("networkUnstructuredSsContext_version2");
        // it parses localId as a Long: a UUID throws NumberFormatException
        assertThat(root.get("localId").asText()).matches("\\d+");
        assertThat(root.get("correlationId").asText()).isEqualTo(CORR);
        // it reads exactly mapMessagesSize message elements
        int messages = 0;
        for (var it = root.fieldNames(); it.hasNext(); ) {
            if (it.next().contains("_R")) {
                messages++;
            }
        }
        assertThat(root.get("mapMessagesSize").asInt()).isEqualTo(messages);
        // UnstructuredSSResponse has no msisdn: a nested one fails "Incomplete element reading"
        JsonNode rsp = root.get("unstructuredSSRequest_Response");
        if (rsp != null) {
            assertThat(rsp.has("msisdn")).isFalse();
        }
    }

    @Test
    void legacyDigitElementSwitchRestoresTheOldShape() {
        AsRequest digit = new AsRequest("vs-1", CORR, "r-2", 2, "251911000001", "*804#", "1", 0);
        try {
            ClassicDialogXmlCodec.useDigitElement("request");
            assertThat(ClassicDialogXmlCodec.encodePull(digit))
                    .contains("<unstructuredSSRequest_Request ").doesNotContain("_Response");
            assertThat(ClassicDialogXmlCodec.encodeNiUserReply(CORR, "2"))
                    .contains("<unstructuredSSRequest_Request ");
        } finally {
            ClassicDialogXmlCodec.useDigitElement("response");
        }
        assertThat(ClassicDialogXmlCodec.encodePull(digit)).contains("<unstructuredSSRequest_Response ");
    }

    @Test
    void sameCorrelationAlwaysGetsTheSameNumericDialogId() {
        long id = ClassicDialogXmlCodec.classicDialogId(CORR);
        assertThat(id).isPositive().isEqualTo(ClassicDialogXmlCodec.classicDialogId(CORR));
        assertThat(ClassicDialogXmlCodec.classicDialogId("12345")).isEqualTo(12345L);
        assertThat(ClassicDialogXmlCodec.classicDialogId("corr-x")).isNotNegative();
        assertThat(ClassicDialogXmlCodec.classicDialogId(null)).isZero();
    }

    // ---- what classic ASes send back ----

    /** Classic servlet pattern: deserialize the gateway's dialog, add the answer, serialize it back. */
    @ParameterizedTest
    @ValueSource(strings = {"pristine", "fork"})
    void classicAsAnswersToAPullDecode(String lib) throws IOException {
        for (String turn : new String[] {"gw-pull-mo", "gw-pull-digit"}) {
            String p = "as-" + lib + "/" + lib + "-" + turn + "-";
            AsResponse menu = ClassicDialogXmlCodec.decodeResponse(res(p + "menu-gsm7.xml"), CORR);
            assertThat(menu.action()).isEqualTo(AsAction.CONTINUE);
            assertThat(menu.text()).isEqualTo("1. Balance\n2. Packages\n3. Exit");
            assertThat(menu.alphabet()).isEqualTo(UssdAlphabet.UCS7);
            // the AS echoes only the numeric localId; the exchange's correlation must win
            assertThat(menu.correlationId()).isEqualTo(CORR);

            AsResponse menuU = ClassicDialogXmlCodec.decodeResponse(res(p + "menu-ucs2.xml"), CORR);
            assertThat(menuU.action()).isEqualTo(AsAction.CONTINUE);
            assertThat(menuU.text()).isEqualTo(AMHARIC);
            assertThat(menuU.alphabet()).isEqualTo(UssdAlphabet.UNICODE);

            AsResponse end = ClassicDialogXmlCodec.decodeResponse(res(p + "end-gsm7.xml"), CORR);
            assertThat(end.action()).isEqualTo(AsAction.END);
            assertThat(end.text()).isEqualTo("Your balance is 10.50 ETB");

            AsResponse endU = ClassicDialogXmlCodec.decodeResponse(res(p + "end-ucs2.xml"), CORR);
            assertThat(endU.action()).isEqualTo(AsAction.END);
            assertThat(endU.text()).isEqualTo(AMHARIC);
            assertThat(endU.alphabet()).isEqualTo(UssdAlphabet.UNICODE);

            AsResponse abort = ClassicDialogXmlCodec.decodeResponse(res(p + "abort.xml"), CORR);
            assertThat(abort.action()).isEqualTo(AsAction.ABORT);
            assertThat(abort.correlationId()).isEqualTo(CORR);
        }
    }

    /** NI pushes built exactly like the classic examples/http-push HTTPPush. */
    @ParameterizedTest
    @ValueSource(strings = {"pristine", "fork"})
    void classicNiPushesDecode(String lib) throws IOException {
        String p = "as-" + lib + "/" + lib + "-as-ni-";
        ClassicNiIngress req = ClassicDialogXmlCodec.decodeNiRequest(res(p + "request-gsm7.xml"));
        assertThat(req.msisdn()).isEqualTo("251911000001");
        assertThat(req.text()).isEqualTo("Welcome\n1. Balance\n2. Packages");
        assertThat(req.notifyOnly()).isFalse();
        // classic opens every NI dialog with localId="0": never a gateway correlation (was: all
        // pushes shared corr "0" and the second subscriber got 409)
        assertThat(req.correlationId()).isNull();

        ClassicNiIngress ntf = ClassicDialogXmlCodec.decodeNiRequest(res(p + "notify-gsm7.xml"));
        assertThat(ntf.notifyOnly()).isTrue();
        assertThat(ntf.text()).isEqualTo("Your bundle expires on 30.12.2026 & costs <5 ETB>");
        assertThat(ntf.correlationId()).isNull();

        ClassicNiIngress hs = ClassicDialogXmlCodec.decodeNiRequest(res(p + "request-ucs2-handshake.xml"));
        assertThat(hs.emptyDialogHandshake()).isTrue();
        assertThat(hs.text()).isEqualTo(AMHARIC);

        ClassicNiIngress cont = ClassicDialogXmlCodec.decodeNiRequest(res(p + "continue-gsm7.xml"));
        assertThat(cont.text()).isEqualTo("You chose 1. Balance 10 ETB\n0. Back");

        assertThat(ClassicDialogXmlCodec.decodeResponse(res(p + "abort.xml"), CORR).action())
                .isEqualTo(AsAction.ABORT);
        assertThat(ClassicDialogXmlCodec.decodeResponse(res(p + "close.xml"), CORR).action())
                .isEqualTo(AsAction.END);
    }
}

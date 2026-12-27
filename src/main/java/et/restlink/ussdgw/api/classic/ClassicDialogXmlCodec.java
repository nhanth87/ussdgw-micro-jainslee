package et.restlink.ussdgw.api.classic;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;

import et.restlink.ussdgw.api.AsAction;
import et.restlink.ussdgw.api.AsRequest;
import et.restlink.ussdgw.api.AsResponse;
import et.restlink.ussdgw.api.UssdAlphabet;
import et.restlink.ussdgw.codec.SmsTextCodec;

/**
 * Lightweight classic-compatible {@code <dialog>} XML codec (no org.mobicents.ussdgateway).
 * Attribute style matches javolution / RestComm fixtures (string= on MAP message elements).
 */
public final class ClassicDialogXmlCodec {
    private static final XmlMapper XML = XmlMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    /**
     * Classic {@code XmlMAPDialog.appCntx}: {@code <name>_version<N>}. The classic library splits on
     * {@code _version}; the bare name throws {@code ArrayIndexOutOfBoundsException} in every AS
     * linked against it (proven with xml-3.0.0 / jSS7 3.0.1336, 2026-12-27).
     */
    private static final String APP_CTX = "networkUnstructuredSsContext_version2";
    /** Same prolog the classic serializer writes. */
    private static final String PROLOG = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>";
    /** Classic TCAP message type attribute ({@code type=}). */
    private static final String BEGIN = "Begin";
    private static final String CONTINUE = "Continue";
    private static final String END = "End";
    private static final String ABORT = "Abort";

    /**
     * Element that carries the subscriber's menu answer toward the AS. Classic = the UE's own
     * {@code unstructuredSSRequest_Response}. {@code ussd.http.classic.digit-element=request}
     * restores the {@code unstructuredSSRequest_Request} the gateway sent before 2026-12-27, for
     * an AS that was written against that build (no rebuild needed: set at boot).
     */
    private static volatile String digitElement = "unstructuredSSRequest_Response";

    /** Boot hook ({@code UssdGatewayBootstrap}): {@code response} (classic, default) or {@code request}. */
    public static void useDigitElement(String mode) {
        digitElement = mode != null && "request".equalsIgnoreCase(mode.trim())
                ? "unstructuredSSRequest_Request" : "unstructuredSSRequest_Response";
    }

    public static String digitElement() {
        return digitElement;
    }
    private static final int DCS = 15;

    private ClassicDialogXmlCodec() {}

    /** MO first pull (generation == 0) → processUnstructuredSSRequest_Request. */
    public static String encodePull(AsRequest req) {
        if (req == null) {
            return "<dialog/>";
        }
        if (req.generation() > 0) {
            return encodeContinue(req);
        }
        StringBuilder sb = new StringBuilder(320);
        openDialog(sb, req, BEGIN, false);
        sb.append("<processUnstructuredSSRequest_Request invokeId=\"0\" dataCodingScheme=\"").append(DCS)
                .append("\" string=\"").append(xmlAttr(req.ussdString())).append("\">");
        appendMsisdn(sb, req.msisdn());
        sb.append("</processUnstructuredSSRequest_Request>");
        sb.append("</dialog>");
        return sb.toString();
    }

    /**
     * The subscriber answered a menu → {@code unstructuredSSRequest_Response} on a
     * {@code type="Continue"} dialog. That is what the classic gateway forwarded (ChildSbb adds
     * the UE's UnstructuredSSResponse to the XmlMAPDialog) and what classic AS servlets switch on
     * ({@code MAPMessageType.unstructuredSSRequest_Response}).
     */
    public static String encodeContinue(AsRequest req) {
        if (req == null) {
            return "<dialog/>";
        }
        StringBuilder sb = new StringBuilder(320);
        openDialog(sb, req, CONTINUE, false);
        // UnstructuredSSResponse has no msisdn: a nested <msisdn> makes the classic library fail
        // ("Incomplete element reading"). The subscriber rides on the dialog as msisdn= instead.
        sb.append('<').append(digitElement).append(" invokeId=\"0\" dataCodingScheme=\"").append(DCS)
                .append("\" string=\"").append(xmlAttr(req.ussdString())).append("\"/>");
        sb.append("</dialog>");
        return sb.toString();
    }

    /**
     * Decode AS→GW pull/callback body.
     * <ul>
     *   <li>{@code processUnstructuredSSRequest_Response} → {@link AsAction#END} (final MO text)</li>
     *   <li>{@code unstructuredSSRequest_Request} + text → {@link AsAction#CONTINUE} (menu)</li>
     *   <li>empty / blank string → {@link AsAction#END}</li>
     *   <li>abort attrs → {@link AsAction#ABORT}</li>
     * </ul>
     * Sync pull may omit {@code localId} — {@code fallbackCorr} from the outstanding pull is used.
     * {@code dataCodingScheme} 72 / 0x48 → UCS-2 alphabet for Amharic/Ethiopic.
     */
    public static AsResponse decodeResponse(String xml, String fallbackCorr) {
        String corr = blankTo(fallbackCorr, "unknown");
        if (xml == null || xml.isBlank()) {
            return new AsResponse(corr, corr, 1, "", AsAction.END, false);
        }
        try {
            JsonNode root = XML.readTree(xml.trim());
            if (root == null || root.isMissingNode()) {
                return new AsResponse(corr, corr, 1, "", AsAction.END, false);
            }
            String sessionId = firstNonBlank(attr(root, "sessionId"), textChild(root, "sessionId"));
            String bridgeId = firstNonBlank(
                    attr(root, "virtualBridgeId"), textChild(root, "virtualBridgeId"));
            Long gateMs = parseLong(firstNonBlank(
                    attr(root, "adaptiveTimeoutMs"), textChild(root, "adaptiveTimeoutMs")));
            // A classic AS echoes back only the numeric localId (its library drops attributes it
            // does not know). A number is the classic TCAP dialog id, never a correlation: skip
            // it and fall back to the correlation of the exchange the answer came back on.
            corr = firstNonBlank(
                    nonNumeric(attr(root, "localId")),
                    nonNumeric(textChild(root, "localId")),
                    attr(root, "correlationId"),
                    textChild(root, "correlationId"),
                    bridgeId,
                    sessionId,
                    corr);
            boolean async = boolAttr(root, "async")
                    || "true".equalsIgnoreCase(textChild(root, "async"));

            if (isAbort(root)) {
                return new AsResponse(corr, corr, 1, "", AsAction.ABORT, async,
                        null, sessionId, bridgeId, gateMs);
            }

            AsWirePayload payload = extractAsWirePayload(root);
            return new AsResponse(corr, corr, 1, payload.text(), payload.action(), async,
                    alphabetFromCbsDcs(payload.dcs()), sessionId, bridgeId, gateMs);
        } catch (Exception e) {
            throw new IllegalArgumentException("decode classic dialog XML", e);
        }
    }

    public static String encodeCallbackAck(AsResponse resp) {
        return encodeNiSnapshot(
                resp == null ? null : resp.correlationId(),
                resp == null ? null : resp.text(),
                resp == null ? AsAction.END : resp.action(),
                false,
                resp == null ? null : resp.sessionId(),
                resp == null ? null : resp.virtualBridgeId(),
                resp == null ? null : resp.adaptiveTimeoutMs());
    }

    public static AsResponse decodeCallback(String xml) {
        return decodeResponse(xml, null);
    }

    /**
     * Encode NI / callback snapshot toward AS.
     * ABORT → mapUserAbortChoice; END → processUnstructuredSSRequest_Response;
     * CONTINUE → unstructuredSSRequest_Request; emptyHandshake sets emptyDialogHandshake.
     */
    /**
     * Classic XmlMAPDialog after peer {@code unstructuredSS-Notify} RESULT: wrap Notify_Response
     * so the parked AS HTTP can END / continue without waiting for AdaptiveTimeout alone.
     */
    public static String encodeNiNotifyResponse(String correlationId) {
        StringBuilder sb = new StringBuilder(200);
        dialogHead(sb, CONTINUE, correlationId);
        appendIdentityAttrs(sb, correlationId, null, null, null, null);
        sb.append(" mapMessagesSize=\"1\" returnMessageOnError=\"false\">");
        sb.append("<unstructuredSSNotify_Response invokeId=\"0\"/>");
        sb.append("</dialog>");
        return sb.toString();
    }

    public static String encodeNiSnapshot(String correlationId, String text, AsAction action,
                                          boolean emptyHandshake) {
        return encodeNiSnapshot(correlationId, text, action, emptyHandshake, null, null, null);
    }

    public static String encodeNiSnapshot(String correlationId, String text, AsAction action,
                                          boolean emptyHandshake, String sessionId,
                                          String virtualBridgeId, Long adaptiveTimeoutMs) {
        return encodeNiSnapshot(correlationId, text, action, emptyHandshake, sessionId,
                virtualBridgeId, adaptiveTimeoutMs, null, null, null);
    }

    /**
     * NI / callback snapshot toward AS. Optional gated fields ({@code jsessionId},
     * {@code gateReason}, {@code observedEwmaMs}) are RestLink-additive for AdaptiveTimeout
     * expiry so the AS can re-push with the same Cookie {@code JSESSIONID}.
     */
    public static String encodeNiSnapshot(String correlationId, String text, AsAction action,
                                          boolean emptyHandshake, String sessionId,
                                          String virtualBridgeId, Long adaptiveTimeoutMs,
                                          String jsessionId, String gateReason,
                                          Long observedEwmaMs) {
        AsAction act = action == null ? AsAction.END : action;
        StringBuilder sb = new StringBuilder(256);
        if (act == AsAction.ABORT) {
            dialogHead(sb, ABORT, correlationId);
            appendIdentityAttrs(sb, correlationId, sessionId, virtualBridgeId, adaptiveTimeoutMs, null,
                    jsessionId, gateReason, observedEwmaMs);
            sb.append(" mapMessagesSize=\"0\" mapUserAbortChoice=\"isUserSpecificReason\"");
            if (emptyHandshake) {
                sb.append(" emptyDialogHandshake=\"true\"");
            }
            sb.append(" returnMessageOnError=\"false\"/>");
            return sb.toString();
        }
        String safe = text == null ? "" : text;
        // Empty handshake ack / END without text carry no MAP message (classic mapMessagesSize=0).
        boolean noMessage = safe.isEmpty() && (emptyHandshake || act != AsAction.CONTINUE);
        openDialog(sb, correlationId, -1, emptyHandshake, sessionId, virtualBridgeId,
                adaptiveTimeoutMs, null, null, jsessionId, gateReason, observedEwmaMs,
                act == AsAction.CONTINUE ? CONTINUE : END, noMessage ? 0 : 1);
        if (!noMessage) {
            String element = act == AsAction.CONTINUE
                    ? "unstructuredSSRequest_Request" : "processUnstructuredSSRequest_Response";
            sb.append('<').append(element).append(" invokeId=\"0\" dataCodingScheme=\"").append(DCS)
                    .append("\" string=\"").append(xmlAttr(safe)).append("\"/>");
        }
        sb.append("</dialog>");
        return sb.toString();
    }

    /**
     * HTTP-NI: the subscriber answered the AS's menu. Classic HttpServerSbb forwarded the UE's
     * {@code unstructuredSSRequest_Response} on a {@code type="Continue"} dialog — an AS reads the
     * digits from that element, never from an {@code unstructuredSSRequest_Request}.
     */
    public static String encodeNiUserReply(String correlationId, String digits) {
        StringBuilder sb = new StringBuilder(256);
        openDialog(sb, correlationId, -1, false, null, null, null, null, null, null, null, null,
                CONTINUE, 1);
        sb.append('<').append(digitElement).append(" invokeId=\"0\" dataCodingScheme=\"").append(DCS)
                .append("\" string=\"").append(xmlAttr(digits == null ? "" : digits)).append("\"/>");
        sb.append("</dialog>");
        return sb.toString();
    }

    /**
     * GW→AS push when AdaptiveTimeout / bridge gate fires: classic XmlMAPDialog with
     * additive RestLink attrs ({@code virtualBridgeId}, {@code adaptiveTimeoutMs},
     * {@code observedEwmaMs}, {@code jsessionId}, {@code gateReason}) and a one-shot
     * {@code unstructuredSSNotify_Request} whose string echoes the gate reason.
     */
    public static String encodeGatedPush(et.restlink.ussdgw.bridge.GatedSessionMeta meta) {
        if (meta == null) {
            return "<dialog/>";
        }
        String reason = notBlank(meta.gateReason()) ? meta.gateReason().trim() : "GATED";
        Long gateMs = meta.gateMs() > 0 ? meta.gateMs() : null;
        StringBuilder sb = new StringBuilder(380);
        dialogHead(sb, BEGIN, meta.correlationId());
        appendIdentityAttrs(sb, meta.correlationId(), meta.sessionId(), meta.virtualBridgeId(),
                gateMs, "BRIDGE", meta.jsessionId(), reason, meta.observedEwmaMs());
        if (meta.networkId() >= 0) {
            sb.append(" networkId=\"").append(meta.networkId()).append('"');
        }
        sb.append(" mapMessagesSize=\"1\" returnMessageOnError=\"false\">");
        sb.append("<unstructuredSSNotify_Request invokeId=\"0\" dataCodingScheme=\"").append(DCS)
                .append("\" string=\"").append(xmlAttr(reason)).append("\">");
        if (notBlank(meta.msisdn())) {
            appendMsisdn(sb, meta.msisdn());
        }
        sb.append("</unstructuredSSNotify_Request>");
        sb.append("</dialog>");
        return sb.toString();
    }

    /** AS→GW NI body: msisdn + USSD text + emptyDialogHandshake + localId. */
    public static ClassicNiIngress decodeNiRequest(String body) {
        if (body == null || body.isBlank()) {
            return new ClassicNiIngress(null, "", null, false, et.restlink.ussdgw.api.AsHttpWireFormat.XML);
        }
        try {
            JsonNode root = XML.readTree(body.trim());
            // A classic AS opens every NI dialog with localId="0" (XmlMAPDialog(ctx, …, 0L, 0L, …)).
            // A numeric localId is a TCAP dialog id, never a gateway correlation: taking it as one
            // made every classic push share corr "0" (second subscriber → 409).
            String corr = firstNonBlank(attr(root, "correlationId"), textChild(root, "correlationId"),
                    nonNumeric(attr(root, "localId")), nonNumeric(textChild(root, "localId")));
            boolean handshake = boolAttr(root, "emptyDialogHandshake")
                    || "true".equalsIgnoreCase(textChild(root, "emptyDialogHandshake"));
            String notifyText = extractNamedString(root, "unstructuredSSNotify_Request");
            String requestText = extractNamedString(root, "unstructuredSSRequest_Request");
            String processText = extractNamedString(root, "processUnstructuredSSRequest_Request");
            // Element present ⇒ notify (classic NI push); request tag alone ⇒ UnstructuredSS-Request.
            boolean notifyOnly = notifyText != null && requestText == null;
            String text = firstNonBlank(notifyText, requestText, processText, "");
            String msisdn = extractMsisdn(root);
            Integer networkId = parseInt(firstNonBlank(attr(root, "networkId"),
                    textChild(root, "networkId")));
            return new ClassicNiIngress(msisdn, text == null ? "" : text, corr, handshake,
                    et.restlink.ussdgw.api.AsHttpWireFormat.XML, networkId, notifyOnly);
        } catch (Exception e) {
            throw new IllegalArgumentException("decode classic NI dialog XML", e);
        }
    }

    // --- helpers ---

    private static void openDialog(StringBuilder sb, AsRequest req, String type, boolean emptyHandshake) {
        openDialog(sb, req.correlationId(), req.networkId(), emptyHandshake,
                req.sessionId(), req.virtualBridgeId(), req.adaptiveTimeoutMs(),
                req.asMode(), null, req.jsessionId(), req.gateReason(), req.observedEwmaMs(),
                req.shortCode(), req.originatedUssd(), req.codeKind(),
                hlrResultForPull(req),
                req.redirectUssd(), req.hopUssd(), type, 1, req.msisdn());
    }

    /**
     * MAP2MAP RE_ROUTE dialog {@code hlrResult}:
     * <ul>
     *   <li>{@code none} — hop empty CLOSE / no RESULT ({@code string=} empty; never echo onto UE)</li>
     *   <li>{@code reject} — hop Dialog REJECT ({@code string=hlr reject})</li>
     *   <li>{@code pending} — early gated pull while hop in flight ({@code string=hlr pending})</li>
     *   <li>{@code responded} — hop returned USSD text ({@code string=} = that text)</li>
     * </ul>
     * Non-MAP2MAP pulls (no redirect/hop attrs) leave {@code hlrResult} unset.
     */
    private static String hlrResultForPull(AsRequest req) {
        if (req == null) {
            return null;
        }
        String ussd = req.ussdString() == null ? "" : req.ussdString();
        if ("hlr pending".equals(ussd)) {
            return "pending";
        }
        if ("hlr reject".equals(ussd)) {
            return "reject";
        }
        // Legacy AS bodies / older GW builds may still send the displayable sentinel.
        if ("hlr none".equals(ussd)) {
            return "none";
        }
        boolean map2map = notBlank(req.redirectUssd()) || notBlank(req.hopUssd());
        if (!map2map) {
            return null;
        }
        if (ussd.isBlank()) {
            return "none";
        }
        return "responded";
    }

    private static void openDialog(StringBuilder sb, String localId, int networkId,
                                   boolean emptyHandshake, String sessionId,
                                   String virtualBridgeId, Long adaptiveTimeoutMs,
                                   String asMode, Boolean async,
                                   String jsessionId, String gateReason, Long observedEwmaMs,
                                   String type, int mapMessagesSize) {
        openDialog(sb, localId, networkId, emptyHandshake, sessionId, virtualBridgeId,
                adaptiveTimeoutMs, asMode, async, jsessionId, gateReason, observedEwmaMs,
                null, null, null, null, null, null, type, mapMessagesSize, null);
    }

    private static void openDialog(StringBuilder sb, String localId, int networkId,
                                   boolean emptyHandshake, String sessionId,
                                   String virtualBridgeId, Long adaptiveTimeoutMs,
                                   String asMode, Boolean async,
                                   String jsessionId, String gateReason, Long observedEwmaMs,
                                   String shortCode, String originatedUssd, String codeKind,
                                   String hlrResult, String redirectUssd, String hopUssd,
                                   String type, int mapMessagesSize, String msisdn) {
        dialogHead(sb, type, localId);
        appendIdentityAttrs(sb, localId, sessionId, virtualBridgeId, adaptiveTimeoutMs, asMode,
                jsessionId, gateReason, observedEwmaMs);
        if (notBlank(shortCode)) {
            sb.append(" shortCode=\"").append(xmlAttr(shortCode)).append('"');
        }
        if (notBlank(originatedUssd)) {
            sb.append(" originatedUssd=\"").append(xmlAttr(originatedUssd)).append('"');
        }
        if (notBlank(codeKind)) {
            sb.append(" codeKind=\"").append(xmlAttr(codeKind)).append('"');
        }
        if (notBlank(redirectUssd)) {
            sb.append(" redirectUssd=\"").append(xmlAttr(redirectUssd)).append('"');
        }
        if (notBlank(hopUssd)) {
            sb.append(" hopUssd=\"").append(xmlAttr(hopUssd)).append('"');
        }
        if (notBlank(hlrResult)) {
            sb.append(" hlrResult=\"").append(xmlAttr(hlrResult)).append('"');
        }
        if (networkId >= 0) {
            sb.append(" networkId=\"").append(networkId).append('"');
        }
        if (notBlank(msisdn)) {
            sb.append(" msisdn=\"").append(xmlAttr(msisdn)).append('"');
        }
        if (emptyHandshake) {
            sb.append(" emptyDialogHandshake=\"true\"");
        }
        if (async != null && async) {
            sb.append(" async=\"true\"");
        }
        sb.append(" mapMessagesSize=\"").append(mapMessagesSize)
                .append("\" returnMessageOnError=\"false\">");
    }

    /**
     * Prolog + {@code <dialog type= appCntx= localId=} the way the classic serializer opens a
     * dialog. {@code localId} must be a number there (the library parses it as a Long), so the
     * gateway correlation travels in {@code correlationId=} and {@code localId} is a stable
     * 63-bit number derived from it.
     */
    private static void dialogHead(StringBuilder sb, String type, String correlationId) {
        sb.append(PROLOG).append("<dialog type=\"").append(type)
                .append("\" appCntx=\"").append(APP_CTX).append('"')
                .append(" localId=\"").append(classicDialogId(correlationId)).append('"');
    }

    /**
     * Numeric classic dialog id for a correlation: the number itself when it already is one,
     * otherwise a stable positive 63-bit value (same correlation → same id on every turn).
     */
    static long classicDialogId(String correlationId) {
        if (!notBlank(correlationId)) {
            return 0L;
        }
        String c = correlationId.trim();
        try {
            return Math.max(0L, Long.parseLong(c));
        } catch (NumberFormatException ignored) {
            // not numeric
        }
        try {
            java.util.UUID u = java.util.UUID.fromString(c);
            return (u.getMostSignificantBits() ^ u.getLeastSignificantBits()) & Long.MAX_VALUE;
        } catch (IllegalArgumentException ignored) {
            // not a UUID
        }
        long h = 1125899906842597L;
        for (int i = 0; i < c.length(); i++) {
            h = 31 * h + c.charAt(i);
        }
        return h & Long.MAX_VALUE;
    }

    /** {@code null} for a purely numeric value (a classic TCAP dialog id), else the value. */
    private static String nonNumeric(String v) {
        if (!notBlank(v)) {
            return null;
        }
        String t = v.trim();
        for (int i = 0; i < t.length(); i++) {
            if (!Character.isDigit(t.charAt(i))) {
                return t;
            }
        }
        return null;
    }

    private static void appendIdentityAttrs(StringBuilder sb, String localId, String sessionId,
                                            String virtualBridgeId, Long adaptiveTimeoutMs,
                                            String asMode) {
        appendIdentityAttrs(sb, localId, sessionId, virtualBridgeId, adaptiveTimeoutMs, asMode,
                null, null, null);
    }

    private static void appendIdentityAttrs(StringBuilder sb, String localId, String sessionId,
                                            String virtualBridgeId, Long adaptiveTimeoutMs,
                                            String asMode, String jsessionId, String gateReason,
                                            Long observedEwmaMs) {
        if (notBlank(localId)) {
            sb.append(" correlationId=\"").append(xmlAttr(localId)).append('"');
        }
        if (notBlank(sessionId)) {
            sb.append(" sessionId=\"").append(xmlAttr(sessionId)).append('"');
        }
        if (notBlank(virtualBridgeId)) {
            sb.append(" virtualBridgeId=\"").append(xmlAttr(virtualBridgeId)).append('"');
        }
        if (adaptiveTimeoutMs != null && adaptiveTimeoutMs > 0) {
            sb.append(" adaptiveTimeoutMs=\"").append(adaptiveTimeoutMs).append('"');
        }
        if (notBlank(asMode)) {
            sb.append(" asMode=\"").append(xmlAttr(asMode)).append('"');
        }
        if (notBlank(jsessionId)) {
            sb.append(" jsessionId=\"").append(xmlAttr(jsessionId)).append('"');
        }
        if (notBlank(gateReason)) {
            sb.append(" gateReason=\"").append(xmlAttr(gateReason)).append('"');
        }
        if (observedEwmaMs != null && observedEwmaMs > 0) {
            sb.append(" observedEwmaMs=\"").append(observedEwmaMs).append('"');
        }
    }

    private static Integer parseInt(String s) {
        if (!notBlank(s)) {
            return null;
        }
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parseLong(String s) {
        if (!notBlank(s)) {
            return null;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void appendMsisdn(StringBuilder sb, String msisdn) {
        if (!notBlank(msisdn)) {
            return;
        }
        sb.append("<msisdn nai=\"international_number\" npi=\"ISDN\" number=\"")
                .append(xmlAttr(msisdn)).append("\"/>");
    }

    private static boolean isAbort(JsonNode root) {
        if (root.has("mapUserAbortChoice") || root.has("mapAbortProviderReason")) {
            return true;
        }
        String type = attr(root, "type");
        return type != null && "abort".equalsIgnoreCase(type);
    }

    private static String extractResponseString(JsonNode root) {
        return extractAsWirePayload(root).text();
    }

    /**
     * Prefer final Response over Request so AS {@code processUnstructuredSSRequest_Response}
     * is never mistaken for a CONTINUE menu (classic-xml mapping).
     */
    private record AsWirePayload(AsAction action, String text, Integer dcs) {
        AsWirePayload {
            if (action == null) {
                action = AsAction.END;
            }
            if (text == null) {
                text = "";
            }
        }
    }

    private static AsWirePayload extractAsWirePayload(JsonNode root) {
        if (root == null) {
            return new AsWirePayload(AsAction.END, "", null);
        }
        if (boolAttr(root, "prearrangedEnd")
                || "true".equalsIgnoreCase(textChild(root, "prearrangedEnd"))) {
            return new AsWirePayload(AsAction.END, "", null);
        }
        ElementPayload finalRsp = elementPayload(root, "processUnstructuredSSRequest_Response");
        if (finalRsp.present()) {
            return new AsWirePayload(AsAction.END, finalRsp.text(), finalRsp.dcs());
        }
        ElementPayload ussRsp = elementPayload(root, "unstructuredSSRequest_Response");
        if (ussRsp.present()) {
            // Subscriber digits toward AS are not an AS→GW menu; treat as END text if present.
            return new AsWirePayload(AsAction.END, ussRsp.text(), ussRsp.dcs());
        }
        ElementPayload notifyRsp = elementPayload(root, "unstructuredSSNotify_Response");
        if (notifyRsp.present()) {
            return new AsWirePayload(AsAction.END, notifyRsp.text(), notifyRsp.dcs());
        }
        ElementPayload menu = elementPayload(root, "unstructuredSSRequest_Request");
        if (menu.present()) {
            String t = menu.text();
            AsAction act = t.isEmpty() ? AsAction.END : AsAction.CONTINUE;
            return new AsWirePayload(act, t, menu.dcs());
        }
        ElementPayload notify = elementPayload(root, "unstructuredSSNotify_Request");
        if (notify.present()) {
            return new AsWirePayload(AsAction.END, notify.text(), notify.dcs());
        }
        return new AsWirePayload(AsAction.END, "", null);
    }

    private record ElementPayload(boolean present, String text, Integer dcs) {
        static ElementPayload absent() {
            return new ElementPayload(false, "", null);
        }
    }

    private static ElementPayload elementPayload(JsonNode root, String element) {
        JsonNode n = root.get(element);
        if (n == null || n.isNull() || n.isMissingNode()) {
            return ElementPayload.absent();
        }
        if (n.isArray()) {
            if (n.isEmpty()) {
                return ElementPayload.absent();
            }
            n = n.get(0);
            if (n == null || n.isNull() || n.isMissingNode()) {
                return ElementPayload.absent();
            }
        }
        String text;
        if (n.isTextual()) {
            text = n.asText();
        } else {
            text = firstNonBlank(attr(n, "string"), textChild(n, "string"), textChild(n, "ussdString"), "");
        }
        Integer dcs = parseInt(firstNonBlank(attr(n, "dataCodingScheme"),
                textChild(n, "dataCodingScheme")));
        return new ElementPayload(true, text == null ? "" : text, dcs);
    }

    /** CBS DCS on AS MAP message → {@link UssdAlphabet} (TS 23.038 §5); omitted → AUTO. */
    static UssdAlphabet alphabetFromCbsDcs(Integer dcs) {
        if (dcs == null) {
            return UssdAlphabet.AUTO;
        }
        return et.restlink.ussdgw.codec.DataCodingSchemes.alphabetOfCbsDcs(dcs);
    }

    private static String extractNamedString(JsonNode root, String element) {
        JsonNode n = root.get(element);
        if (n == null || n.isNull() || n.isMissingNode()) {
            return null;
        }
        // mapMessagesSize>1 → Jackson may expose duplicate tags as an array; first wins.
        if (n.isArray()) {
            if (n.isEmpty()) {
                return null;
            }
            n = n.get(0);
            if (n == null || n.isNull() || n.isMissingNode()) {
                return null;
            }
        }
        if (n.isTextual()) {
            return n.asText();
        }
        String attr = attr(n, "string");
        if (attr != null) {
            return attr;
        }
        String child = textChild(n, "string");
        if (child != null) {
            return child;
        }
        String ussd = textChild(n, "ussdString");
        return ussd;
    }

    private static String extractMsisdn(JsonNode root) {
        String direct = attr(root, "msisdn");
        if (notBlank(direct)) {
            return direct;
        }
        JsonNode msisdn = root.get("msisdn");
        if (msisdn != null && !msisdn.isNull()) {
            String num = firstNonBlank(attr(msisdn, "number"), textChild(msisdn, "number"),
                    msisdn.isTextual() ? msisdn.asText() : null);
            if (notBlank(num)) {
                return num;
            }
        }
        // Classic XmlMAPDialog carries the subscriber as destinationReference AddressString
        // (number=…). NI AS bodies often omit a nested <msisdn> and rely on this alone.
        JsonNode destRef = root.get("destinationReference");
        if (destRef != null && !destRef.isNull()) {
            String num = firstNonBlank(attr(destRef, "number"), textChild(destRef, "number"),
                    destRef.isTextual() ? destRef.asText() : null);
            if (notBlank(num)) {
                return num;
            }
        }
        String destAttr = attr(root, "destinationReference");
        if (notBlank(destAttr)) {
            return destAttr;
        }
        for (String el : new String[] {
                "unstructuredSSNotify_Request",
                "unstructuredSSRequest_Request",
                "processUnstructuredSSRequest_Request"
        }) {
            JsonNode msg = root.get(el);
            if (msg == null || msg.isNull()) {
                continue;
            }
            JsonNode nested = msg.get("msisdn");
            if (nested != null && !nested.isNull()) {
                String num = firstNonBlank(attr(nested, "number"), textChild(nested, "number"),
                        nested.isTextual() ? nested.asText() : null);
                if (notBlank(num)) {
                    return num;
                }
            }
            String flat = attr(msg, "msisdn");
            if (notBlank(flat)) {
                return flat;
            }
        }
        return null;
    }

    private static String attr(JsonNode n, String name) {
        if (n == null) return null;
        JsonNode a = n.get(name);
        if (a != null && !a.isNull() && a.isValueNode()) {
            return a.asText();
        }
        // Jackson XML sometimes keeps attributes under ""
        return null;
    }

    private static boolean boolAttr(JsonNode n, String name) {
        String v = attr(n, name);
        return v != null && ("true".equalsIgnoreCase(v) || "1".equals(v));
    }

    private static String textChild(JsonNode n, String name) {
        if (n == null) return null;
        JsonNode c = n.get(name);
        if (c == null || c.isNull() || c.isMissingNode()) {
            return null;
        }
        if (c.isValueNode()) {
            return c.asText();
        }
        return null;
    }

    private static String xmlAttr(String s) {
        if (s == null) {
            return "";
        }
        // Attribute-value normalisation turns a literal LF/CR/TAB into a space; escape them the
        // way the classic serializer does so a multi-line menu keeps its lines.
        return s.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\n", "&#10;")
                .replace("\r", "&#13;")
                .replace("\t", "&#9;");
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String blankTo(String s, String def) {
        return notBlank(s) ? s.trim() : def;
    }

    private static String firstNonBlank(String... vals) {
        if (vals == null) return null;
        for (String v : vals) {
            if (notBlank(v)) {
                return v.trim();
            }
        }
        return null;
    }
}

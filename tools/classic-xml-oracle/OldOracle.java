import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import org.mobicents.ussdgateway.EventsSerializeFactory;
import org.mobicents.ussdgateway.XmlMAPDialog;
import org.mobicents.protocols.ss7.map.api.*;
import org.mobicents.protocols.ss7.map.api.primitives.*;
import org.mobicents.protocols.ss7.map.api.datacoding.CBSDataCodingScheme;
import org.mobicents.protocols.ss7.map.api.service.supplementary.*;
import org.mobicents.protocols.ss7.map.datacoding.CBSDataCodingSchemeImpl;
import org.mobicents.protocols.ss7.map.dialog.MAPUserAbortChoiceImpl;
import org.mobicents.protocols.ss7.map.primitives.*;
import org.mobicents.protocols.ss7.map.service.supplementary.*;
import org.mobicents.protocols.ss7.tcap.api.MessageType;

/**
 * Classic oracle: the 2016 Restcomm ussdgateway XML library (xml-3.0.0-SNAPSHOT, javolution,
 * jSS7 3.0.1336) — what AS servlets written for the JBoss/WildFly gateway link against.
 *
 *   decode <file...>        parse GW→AS bodies the way a classic AS does; print what it sees
 *   reply  <in> <out> <kind> classic AS servlet pattern: deserialize GW body, add reply, serialize
 *   encode <outdir>         AS-originated bodies (NI push, abort, close) built with the classic API
 */
public class OldOracle {
    static final EventsSerializeFactory F = new EventsSerializeFactory();
    static final MAPApplicationContext CTX = MAPApplicationContext.getInstance(
            MAPApplicationContextName.networkUnstructuredSsContext, MAPApplicationContextVersion.version2);
    static final String AMHARIC = "እንኳን ደህና መጡ\n1. ሂሳብ\n2. ጥቅል";

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "decode" -> { for (int i = 1; i < a.length; i++) decode(Path.of(a[i])); }
            case "reply" -> reply(Path.of(a[1]), Path.of(a[2]), a[3]);
            case "encode" -> encode(Path.of(a[1]));
            default -> throw new IllegalArgumentException(a[0]);
        }
    }

    static void decode(Path p) {
        String name = p.getFileName().toString();
        try {
            XmlMAPDialog d = F.deserialize(new ByteArrayInputStream(Files.readAllBytes(p)));
            System.out.println(name + " | " + describe(d));
        } catch (Throwable t) {
            System.out.println(name + " | FAIL " + t);
        }
    }

    static String describe(XmlMAPDialog d) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("type=").append(d.getTCAPMessageType())
          .append(" appCntx=").append(d.getApplicationContext())
          .append(" localId=").append(d.getLocalDialogId())
          .append(" remoteId=").append(d.getRemoteDialogId())
          .append(" networkId=").append(d.getNetworkId())
          .append(" emptyHandshake=").append(d.getEmptyDialogHandshake())
          .append(" abort=").append(d.getMAPUserAbortChoice())
          .append(" destRef=").append(addr(d.getReceivedDestReference()))
          .append(" origRef=").append(addr(d.getReceivedOrigReference()))
          .append(" msgs=").append(d.getMAPMessages().size());
        for (MAPMessage m : d.getMAPMessages()) {
            sb.append(" [").append(m.getMessageType()).append(" invokeId=").append(m.getInvokeId());
            USSDString s = null; CBSDataCodingScheme dcs = null; ISDNAddressString msisdn = null;
            if (m instanceof ProcessUnstructuredSSRequest r) { s = r.getUSSDString(); dcs = r.getDataCodingScheme(); msisdn = r.getMSISDNAddressString(); }
            if (m instanceof ProcessUnstructuredSSResponse r) { s = r.getUSSDString(); dcs = r.getDataCodingScheme(); }
            if (m instanceof UnstructuredSSRequest r) { s = r.getUSSDString(); dcs = r.getDataCodingScheme(); msisdn = r.getMSISDNAddressString(); }
            if (m instanceof UnstructuredSSResponse r) { s = r.getUSSDString(); dcs = r.getDataCodingScheme(); }
            if (m instanceof UnstructuredSSNotifyRequest r) { s = r.getUSSDString(); dcs = r.getDataCodingScheme(); msisdn = r.getMSISDNAddressString(); }
            if (dcs != null) sb.append(" dcs=").append(dcs.getCode());
            if (s != null) sb.append(" text=").append(quote(s.getString(null)));
            if (msisdn != null) sb.append(" msisdn=").append(msisdn.getAddress())
                    .append('/').append(msisdn.getAddressNature()).append('/').append(msisdn.getNumberingPlan());
            sb.append(']');
        }
        return sb.toString();
    }

    static String addr(AddressString a) { return a == null ? "-" : a.getAddress(); }
    static String quote(String s) { return '"' + s.replace("\n", "\\n") + '"'; }

    static USSDString ussd(String text, int dcs) throws Exception {
        return new USSDStringImpl(text, new CBSDataCodingSchemeImpl(dcs), null);
    }

    static ISDNAddressString isdn(String n) {
        return new ISDNAddressStringImpl(AddressNature.international_number, NumberingPlan.ISDN, n);
    }

    /** Classic AS servlet: reuse the GW's dialog object, add the reply, serialize it back. */
    static void reply(Path in, Path out, String kind) throws Exception {
        XmlMAPDialog d = F.deserialize(new ByteArrayInputStream(Files.readAllBytes(in)));
        Long invokeId = d.getMAPMessages().isEmpty() ? null : d.getMAPMessages().get(0).getInvokeId();
        d.reset();
        switch (kind) {
            case "end-gsm7" -> {
                ProcessUnstructuredSSResponse r = new ProcessUnstructuredSSResponseImpl(
                        new CBSDataCodingSchemeImpl(15), ussd("Your balance is 10.50 ETB", 15));
                if (invokeId != null) r.setInvokeId(invokeId);
                d.setTCAPMessageType(MessageType.End);
                d.addMAPMessage(r);
                d.close(false);
            }
            case "end-ucs2" -> {
                ProcessUnstructuredSSResponse r = new ProcessUnstructuredSSResponseImpl(
                        new CBSDataCodingSchemeImpl(72), ussd(AMHARIC, 72));
                if (invokeId != null) r.setInvokeId(invokeId);
                d.setTCAPMessageType(MessageType.End);
                d.addMAPMessage(r);
                d.close(false);
            }
            case "menu-gsm7" -> {
                UnstructuredSSRequest r = new UnstructuredSSRequestImpl(new CBSDataCodingSchemeImpl(15),
                        ussd("1. Balance\n2. Packages\n3. Exit", 15), null, null);
                d.setTCAPMessageType(MessageType.Continue);
                d.addMAPMessage(r);
            }
            case "menu-ucs2" -> {
                UnstructuredSSRequest r = new UnstructuredSSRequestImpl(new CBSDataCodingSchemeImpl(72),
                        ussd(AMHARIC, 72), null, null);
                d.setTCAPMessageType(MessageType.Continue);
                d.addMAPMessage(r);
            }
            case "abort" -> {
                MAPUserAbortChoiceImpl ab = new MAPUserAbortChoiceImpl();
                ab.setUserSpecificReason();
                d.setTCAPMessageType(MessageType.Abort);
                d.abort(ab);
            }
            default -> throw new IllegalArgumentException(kind);
        }
        Files.write(out, F.serialize(d));
    }

    /** AS-originated bodies, exactly as examples/http-push/HTTPPush.java builds them. */
    static void encode(Path dir) throws Exception {
        Files.createDirectories(dir);
        String isdn = "251911000001";

        XmlMAPDialog req = new XmlMAPDialog(CTX, null, null, 0L, 0L, null, null);
        req.setCustomInvokeTimeOut(30000);
        req.setEmptyDialogHandshake(false);
        req.setTCAPMessageType(MessageType.Begin);
        req.addMAPMessage(new UnstructuredSSRequestImpl(new CBSDataCodingSchemeImpl(15),
                ussd("Welcome\n1. Balance\n2. Packages", 15), new AlertingPatternImpl(AlertingLevel.Level1), isdn(isdn)));
        Files.write(dir.resolve("as-ni-request-gsm7.xml"), F.serialize(req));

        XmlMAPDialog reqU = new XmlMAPDialog(CTX, null, null, 0L, 0L, null, null);
        reqU.setTCAPMessageType(MessageType.Begin);
        reqU.setEmptyDialogHandshake(true);
        reqU.addMAPMessage(new UnstructuredSSRequestImpl(new CBSDataCodingSchemeImpl(72),
                ussd(AMHARIC, 72), new AlertingPatternImpl(AlertingLevel.Level1), isdn(isdn)));
        Files.write(dir.resolve("as-ni-request-ucs2-handshake.xml"), F.serialize(reqU));

        XmlMAPDialog notify = new XmlMAPDialog(CTX, null, null, 0L, 0L, null, null);
        notify.setCustomInvokeTimeOut(30000);
        notify.setTCAPMessageType(MessageType.Begin);
        notify.addMAPMessage(new UnstructuredSSNotifyRequestImpl(new CBSDataCodingSchemeImpl(15),
                ussd("Your bundle expires on 30.12.2026 & costs <5 ETB>", 15), new AlertingPatternImpl(AlertingLevel.Level1), isdn(isdn)));
        Files.write(dir.resolve("as-ni-notify-gsm7.xml"), F.serialize(notify));

        // second leg of an NI menu: classic HTTPPush reuses the dialog: reset() + Continue
        XmlMAPDialog cont = new XmlMAPDialog(CTX, null, null, 0L, 0L, null, null);
        cont.setTCAPMessageType(MessageType.Continue);
        cont.addMAPMessage(new UnstructuredSSRequestImpl(new CBSDataCodingSchemeImpl(15),
                ussd("You chose 1. Balance 10 ETB\n0. Back", 15), new AlertingPatternImpl(AlertingLevel.Level1), isdn(isdn)));
        Files.write(dir.resolve("as-ni-continue-gsm7.xml"), F.serialize(cont));

        XmlMAPDialog close = new XmlMAPDialog(CTX, null, null, 0L, 0L, null, null);
        close.setTCAPMessageType(MessageType.End);
        close.close(false);
        Files.write(dir.resolve("as-ni-close.xml"), F.serialize(close));

        XmlMAPDialog abort = new XmlMAPDialog(CTX, null, null, 0L, 0L, null, null);
        MAPUserAbortChoiceImpl ab = new MAPUserAbortChoiceImpl();
        ab.setUserSpecificReason();
        abort.setTCAPMessageType(MessageType.Abort);
        abort.abort(ab);
        Files.write(dir.resolve("as-ni-abort.xml"), F.serialize(abort));
    }
}

import et.restlink.ussdgw.api.*;
import et.restlink.ussdgw.api.classic.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** New gateway side of the classic-XML interop check. */
public class NewSide {
    public static void main(String[] a) throws Exception {
        if (a[0].equals("encode")) encode(Path.of(a[1]));
        else for (int i = 1; i < a.length; i++) decode(Path.of(a[i]));
    }

    static void w(Path dir, String name, String body) throws Exception {
        Files.writeString(dir.resolve(name), body, StandardCharsets.UTF_8);
    }

    static void encode(Path dir) throws Exception {
        Files.createDirectories(dir);
        String corr = "6f1c2a9e-3b7d-4c1e-9a2f-0d8e5b4c7a11";
        // MO first pull exactly as MapUssdParentSbb builds it
        AsRequest mo = new AsRequest("vs-1", corr, "r-1", 0, "251911000001", "*804#", "*804#", 0)
                .withOriginated("*804#", "EXACT");
        w(dir, "gw-pull-mo.xml", ClassicDialogXmlCodec.encodePull(mo));
        // MS digit continue (generation 2)
        AsRequest dig = new AsRequest("vs-1", corr, "r-2", 2, "251911000001", "*804#", "1", 0);
        w(dir, "gw-pull-digit.xml", ClassicDialogXmlCodec.encodePull(dig));
        // Amharic / special characters in the subscriber string
        AsRequest special = new AsRequest("vs-1", corr, "r-3", 0, "251911000001", "*101*1*2#",
                "*101*1*2#&<\"x\">", 0);
        w(dir, "gw-pull-special.xml", ClassicDialogXmlCodec.encodePull(special));
        // NI replies toward the AS
        w(dir, "gw-ni-continue.xml", ClassicDialogXmlCodec.encodeNiUserReply(corr, "2"));
        w(dir, "gw-ni-menu-ack.xml", ClassicDialogXmlCodec.encodeNiSnapshot(corr, "1. A\n2. B", AsAction.CONTINUE, false));
        w(dir, "gw-ni-end.xml", ClassicDialogXmlCodec.encodeNiSnapshot(corr, "Thank you", AsAction.END, false));
        w(dir, "gw-ni-handshake.xml", ClassicDialogXmlCodec.encodeNiSnapshot(corr, "", AsAction.CONTINUE, true));
        w(dir, "gw-ni-abort.xml", ClassicDialogXmlCodec.encodeNiSnapshot(corr, "", AsAction.ABORT, false));
        w(dir, "gw-ni-notify-response.xml", ClassicDialogXmlCodec.encodeNiNotifyResponse(corr));
    }

    static void decode(Path p) throws Exception {
        String body = Files.readString(p, StandardCharsets.UTF_8);
        String name = p.getFileName().toString();
        try {
            AsResponse r = ClassicDialogXmlCodec.decodeResponse(body, "pull-corr");
            System.out.println(name + " | asResponse action=" + r.action() + " corr=" + r.correlationId()
                    + " alphabet=" + r.alphabet() + " text=\"" + r.text().replace("\n", "\\n") + "\"");
        } catch (Throwable t) {
            System.out.println(name + " | asResponse FAIL " + t);
        }
        try {
            ClassicNiIngress n = ClassicDialogXmlCodec.decodeNiRequest(body);
            System.out.println(name + " | niIngress msisdn=" + n.msisdn() + " corr=" + n.correlationId()
                    + " notifyOnly=" + n.notifyOnly() + " handshake=" + n.emptyDialogHandshake()
                    + " networkId=" + n.networkId() + " text=\"" + n.text().replace("\n", "\\n") + "\"");
        } catch (Throwable t) {
            System.out.println(name + " | niIngress FAIL " + t);
        }
    }
}

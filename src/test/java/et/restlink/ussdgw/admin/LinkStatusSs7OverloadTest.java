package et.restlink.ussdgw.admin;

import com.microjainslee.ra.jss7.Ss7ResourceAdaptor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code /admin/status.json} tells whether ra-jss7 overload control is on and what it refused. */
class LinkStatusSs7OverloadTest {

    @Test
    void reportsOffAndZeroWithoutAnRa() {
        LinkStatusService status = new LinkStatusService();

        assertThat(status.snapshot())
                .containsEntry("ss7.overloadControl", false)
                .containsEntry("ss7.refusedDialogs", 0L);
    }

    @Test
    void reportsTheBoundRasSetting() {
        Ss7ResourceAdaptor ra = new Ss7ResourceAdaptor();
        ra.setOverloadControl(true);
        LinkStatusService status = new LinkStatusService();
        status.bindSs7(ra);

        assertThat(status.snapshot())
                .containsEntry("ss7.overloadControl", true)
                .containsEntry("ss7.refusedDialogs", 0L);
    }
}

# classic-xml-oracle

Checks the gateway's classic XmlMAPDialog wire with the XML library that ASes written for the old
JBoss/WildFly gateway link against — the real library, not a hand-written fixture.

| Oracle | Library | Why |
|---|---|---|
| `OldOracle` | Restcomm ussdgateway `xml-3.0.0-SNAPSHOT` (javolution 5.5.1, jSS7 3.0.1336) | the classic library an AS servlet uses; strict |
| `ForkOracle` | the `xml-7.3.1-SNAPSHOT` fork the Digicom WildFly gateway ran (Jackson) | what the old Digicom gateway itself parsed |
| `NewSide` | this gateway's `ClassicDialogXmlCodec` | encodes every body the gateway sends; decodes the AS bodies |

`OldOracle reply` follows the classic servlet pattern: deserialize the gateway's dialog, `reset()`,
add the answer (`ProcessUnstructuredSSResponse` / `UnstructuredSSRequest`), serialize the same
object back. `OldOracle encode` builds NI pushes exactly like `examples/http-push/HTTPPush.java`.

Run: `tools/classic-xml-oracle/run.sh` (needs the jars listed in the script header in `~/.m2`).

The results are frozen as test fixtures in `src/test/resources/classic-oracle/` and checked by
`ClassicOracleInteropTest` on every build. A codec change that alters a `gw/` golden must be
re-run through this tool first; only then refresh the golden.

What the classic library enforces (each was a break found on 2026-12-27):
- `appCntx` must be `<name>_version<N>`; the bare name throws `ArrayIndexOutOfBoundsException`.
- `localId` is parsed as a Long; a UUID throws `NumberFormatException`. The gateway sends a stable
  numeric `localId` and its correlation in `correlationId=`.
- `mapMessagesSize` says how many message elements to read.
- The subscriber's menu answer is `unstructuredSSRequest_Response`, which has no `msisdn` child
  (a nested one fails "Incomplete element reading"); the MSISDN rides on the dialog as `msisdn=`.
- Every NI dialog a classic AS opens has `localId="0"`: never a gateway correlation.

package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.attestation.LabPersistentIntentTest.APPROVER;
import static ru.safeai.attestation.LabPersistentIntentTest.OWNER;
import static ru.safeai.attestation.LabPersistentIntentTest.START;

/** Real signed trust, simulated JDBC. Live reconciliation is separately mandatory in V111 IT. */
final class LabTrustedContextTest {
    private static final Instant NOW = START.plusSeconds(240);
    private static int checks;
    private LabTrustedContextTest() { }

    private static void check(String label, boolean value) {
        if (!value) throw new AssertionError(label);
        checks++;
        System.out.println("PASS TRUSTED CONTEXT " + label);
    }

    private static final class MutableClock extends Clock {
        Instant now = NOW;
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }

    private static final class Fixture {
        final LabIndependentInventoryTest.Fixture data = new LabIndependentInventoryTest.Fixture();
        final MutableClock clock = new MutableClock();
        final LabTrustFixture.Material material;
        final AtomicInteger snapshots = new AtomicInteger(), pins = new AtomicInteger();
        final AtomicInteger inventories = new AtomicInteger(), authorities = new AtomicInteger(), identities = new AtomicInteger();
        LabCandidateHandoff.Intent intent;
        IndependentTrustReader trust;
        LabSourceEvidenceV3.InventorySource inventory = (r,o) -> {
            inventories.incrementAndGet();
            return Optional.of(data.observation);
        };
        IdentityBindingService.Authority authority = (r,o,a) -> {
            authorities.incrementAndGet();
            return Optional.of(data.authority());
        };
        IdentityBindingService.Registry registry = (o,a) -> {
            identities.incrementAndGet();
            return Optional.of(data.state.pair());
        };

        Fixture(Instant until) throws Exception {
            material = LabTrustFixture.create(NOW, until);
            bind(material.pin());
            reader(material::snapshot, material::pinBytes);
        }

        void bind(ExternalPin expected) throws Exception {
            var s = data.state;
            var state = new LabCandidateHandoff.State(s.binding(), s.pair(), s.holdRevision(), s.grantId(),
                s.grantRevision(), s.grantExpiresAt(), expected.deploymentId(), expected.revision(), expected.snapshotSha256());
            intent = new LabCandidateHandoff.Intent(data.intent.operation(), data.intent.permitId(), state,
                data.intent.createdAt(), data.intent.expiresAt());
            data.receipt.fill(intent);
        }

        void reader(IndependentTrustReader.Source snapshot, IndependentTrustReader.Source pin) {
            trust = new IndependentTrustReader(material.pin().deploymentId(), material.root(), material.fingerprint(),
                () -> { snapshots.incrementAndGet(); return snapshot.read(); },
                () -> { pins.incrementAndGet(); return pin.read(); }, clock);
        }

        Optional<LabSourceEvidenceV3.Prepared> prepare() {
            return LabSourceEvidenceV3.prepareTrusted(intent, OWNER, APPROVER, registry, authority, trust, inventory,
                new JdbcPersistentIntentLab(new LabPersistentIntentTest.Jdbc().source(), data.receipt.source()), clock);
        }
    }

    static LabSourceEvidenceV3.Prepared shortReceiptFixture() throws Exception {
        return new Fixture(NOW.plusSeconds(2)).prepare().orElseThrow();
    }

    private static void checkValidContext() throws Exception {
        var valid = new Fixture(NOW.plusSeconds(600));
        var result = valid.prepare().orElseThrow();
        check("valid diagnostic bytes", result.bytes().length > 0);
        try (var in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(result.bytes()))) {
            check("distinct strict lab domain", in.readUTF().equals("SAFEAI_LAB_SOURCE_EVIDENCE_V3_TRUSTED_CONTEXT_CANDIDATE"));
        }
        check("four independent observations and eight pin reads", valid.snapshots.get()==4 && valid.pins.get()==8
            && valid.inventories.get()==4 && valid.authorities.get()==4 && valid.identities.get()==4);
        check("exactly one receipt attempt", valid.data.receipt.opened==1);
        check("whole attempt lifetime", result.expiresAt().equals(NOW.plusSeconds(15)));
        var shortWindow = new Fixture(NOW.plusSeconds(2));
        check("trust deadline shortens candidate", shortWindow.prepare().orElseThrow().expiresAt().equals(NOW.plusSeconds(2)));

    }

    private static Fixture trustReadFaultFixture(int target, int mode) throws Exception {
        var f = new Fixture(NOW.plusSeconds(600));
        f.reader(() -> {
            if (f.snapshots.get()!=target) return f.material.snapshot();
            if (mode==0) throw new IOException("Unavailable fixture");
            if (mode==1) return null;
            if (mode==2) {
                byte[] bytes=f.material.snapshot().clone();
                bytes[bytes.length-1]^=1;
                return bytes;
            }
            return f.material.rotatedSnapshot();
        }, () -> mode==3 && f.inventories.get()>=target ? f.material.rotatedPin() : f.material.pinBytes());
        return f;
    }

    private static Fixture mismatchedPinFixture(int variant) throws Exception {
        var f=new Fixture(NOW.plusSeconds(600));
        var p=f.material.pin();
        f.bind(switch (variant) {
            case 0 -> new ExternalPin(UUID.randomUUID(), p.revision(), p.snapshotSha256());
            case 1 -> new ExternalPin(p.deploymentId(), p.revision()+1, p.snapshotSha256());
            default -> new ExternalPin(p.deploymentId(), p.revision(), "f".repeat(64));
        });
        return f;
    }

    private static Fixture expiringAuthorityFixture(int at) throws Exception {
        var f=new Fixture(NOW.plusSeconds(1));
        f.authority=(r,o,a)-> {
            if (f.authorities.incrementAndGet()==at) f.clock.now=NOW.plusSeconds(1);
            return Optional.of(f.data.authority());
        };
        return f;
    }

    private static Fixture staleAuthorityFixture(int at) throws Exception {
        var f=new Fixture(NOW.plusSeconds(600));
        f.authority=(r,o,a)-> {
            var actual=f.data.authority();
            if (f.authorities.incrementAndGet()!=at) return Optional.of(actual);
            return Optional.of(new ru.safeai.gateway.erasure.ChatExecutionAuthorityReader.Observation(
                actual.requestId(), actual.organizationId(), actual.approverId(), actual.grantId(), actual.grantRevision(),
                actual.grantExpiresAt(), NOW.minusNanos(1), actual.ownerId(), actual.reviewerId(), actual.chatId(),
                actual.caseVersion(), actual.resourceVersion(), actual.reviewVersion(), actual.holdRevision(),
                actual.ownerTokenVersion(), actual.reviewerTokenVersion(), actual.approverTokenVersion(),
                actual.organizationAuthVersion(), actual.policyVersion(), actual.authorityEpoch(), actual.allHoldsEpoch(), actual.intakeDigest()));
        };
        return f;
    }

    private static Fixture registryDriftFixture(int at, boolean rotate) throws Exception {
        var f=new Fixture(NOW.plusSeconds(600));
        var original=f.data.state.pair();
        var advanced=new IdentityBindingService.Pair(original.owner(),original.approver(),original.registryEpoch()+1);
        f.registry=(o,a)->Optional.of(f.identities.incrementAndGet()>=at?advanced:original);
        if (rotate) {
            f.reader(()->f.snapshots.get()>=at?f.material.rotatedSnapshot():f.material.snapshot(),
                ()->f.inventories.get()>=at?f.material.rotatedPin():f.material.pinBytes());
        }
        return f;
    }

    private static void checkTrustReadFaults() throws Exception {
        // Each read is independently mandatory on either side of the commit.
        for (int at=1; at<=4; at++) {
            for (int fault=0; fault<4; fault++) {
                var f = trustReadFaultFixture(at, fault);
                check("trust fault at read "+at+" kind "+fault, f.prepare().isEmpty()
                    && f.inventories.get()==at && f.data.receipt.opened==(at<=2?0:1));
            }
        }
        var stale = new Fixture(NOW.plusSeconds(600));
        stale.reader(stale.material::snapshot, stale.material::rotatedPin);
        check("stale snapshot with newer external pin", stale.prepare().isEmpty() && stale.data.receipt.opened==0);
        for (int variant=0; variant<3; variant++) {
            var f = mismatchedPinFixture(variant);
            check("intent cannot supply trust field "+variant, f.prepare().isEmpty() && f.data.receipt.opened==0);
        }
        var unavailable=new Fixture(NOW.plusSeconds(600));
        unavailable.reader(unavailable.material::snapshot, () -> { throw new IOException("No witness"); });
        check("unavailable external pin", unavailable.prepare().isEmpty() && unavailable.data.receipt.opened==0);
        var noTrust=new Fixture(NOW.plusSeconds(600));
        noTrust.trust=null;
        check("no trust source denies", noTrust.prepare().isEmpty() && noTrust.data.receipt.opened==0);
    }

    private static void checkIndependentSources() throws Exception {
        var noInventory=new Fixture(NOW.plusSeconds(600));
        noInventory.inventory=null;
        check("no inventory source denies", noInventory.prepare().isEmpty() && noInventory.data.receipt.opened==0);
        for (int at : new int[]{2,4}) {
            var f = expiringAuthorityFixture(at);
            check("expiry after authority confirmation "+at, f.prepare().isEmpty() && f.data.receipt.opened==(at==2?0:1));
        }
        var rollback=new Fixture(NOW.plusSeconds(600));
        rollback.authority=(r,o,a)-> {
            if (rollback.authorities.incrementAndGet()==2) rollback.clock.now=NOW.minusNanos(1);
            return Optional.of(rollback.data.authority());
        };
        check("clock rollback denies", rollback.prepare().isEmpty() && rollback.data.receipt.opened==0);
        var deniedAuthority=new Fixture(NOW.plusSeconds(600));
        deniedAuthority.authority=(r,o,a)->Optional.empty();
        check("trust cannot substitute authority", deniedAuthority.prepare().isEmpty() && deniedAuthority.data.receipt.opened==0);
        // Authority may not reuse a recently cached observation across requests.
        for (int at : new int[]{1,3}) {
            var f = staleAuthorityFixture(at);
            check("stale authority read "+at, f.prepare().isEmpty() && f.data.receipt.opened==(at==1?0:1));
        }
        var deniedIdentity=new Fixture(NOW.plusSeconds(600));
        deniedIdentity.registry=(o,a)->Optional.empty();
        check("trust cannot substitute registry", deniedIdentity.prepare().isEmpty() && deniedIdentity.data.receipt.opened==0);
        var deniedInventory=new Fixture(NOW.plusSeconds(600));
        deniedInventory.inventory=(r,o)->Optional.empty();
        check("trust cannot substitute inventory", deniedInventory.prepare().isEmpty() && deniedInventory.data.receipt.opened==0);
        var interrupted=new Fixture(NOW.plusSeconds(600));
        interrupted.reader(() -> { throw new InterruptedException("fixture"); }, interrupted.material::pinBytes);
        boolean interruptDenied;
        boolean interruptPreserved;
        try {
            interruptDenied=interrupted.prepare().isEmpty();
        } finally {
            interruptPreserved=Thread.interrupted();
        }
        check("interruption is preserved",interruptDenied && interruptPreserved && interrupted.data.receipt.opened==0);
        var closeFault=new Fixture(NOW.plusSeconds(600));
        closeFault.data.receipt.failClose=true;
        check("ambiguous receipt not retried", closeFault.prepare().isEmpty() && closeFault.data.receipt.opened==1
            && closeFault.snapshots.get()==2);
    }

    private static void checkRepeatedSourceFailures() throws Exception {
        for (int at=1; at<=4; at++) {
            final int target=at;
            for (boolean sourceFailure : new boolean[]{false,true}) {
                var a=new Fixture(NOW.plusSeconds(600));
                a.authority=(r,o,actor)-> {
                    if (a.authorities.incrementAndGet()==target) {
                        if (sourceFailure) throw new java.sql.SQLException("Authority fixture unavailable");
                        return Optional.empty();
                    }
                    return Optional.of(a.data.authority());
                };
                check("authority failure read "+at+" exception "+sourceFailure,
                    a.prepare().isEmpty() && a.authorities.get()==at && a.data.receipt.opened==(at<=2?0:1));
                var i=new Fixture(NOW.plusSeconds(600));
                i.inventory=(r,o)-> {
                    if (i.inventories.incrementAndGet()==target) {
                        if (sourceFailure) throw new java.sql.SQLException("Inventory fixture unavailable");
                        return Optional.empty();
                    }
                    return Optional.of(i.data.observation);
                };
                check("inventory failure read "+at+" exception "+sourceFailure,
                    i.prepare().isEmpty() && i.inventories.get()==at && i.data.receipt.opened==(at<=2?0:1));
                var identity=new Fixture(NOW.plusSeconds(600));
                identity.registry=(o,aId)-> {
                    if (identity.identities.incrementAndGet()==target) {
                        if (sourceFailure) throw new java.sql.SQLException("Registry fixture unavailable");
                        return Optional.empty();
                    }
                    return Optional.of(identity.data.state.pair());
                };
                check("registry failure read "+at+" exception "+sourceFailure,
                    identity.prepare().isEmpty() && identity.identities.get()==at && identity.data.receipt.opened==(at<=2?0:1));
            }
        }
        for (int at : new int[]{2,4}) {
            for (boolean rotate : new boolean[]{false,true}) {
                var f = registryDriftFixture(at, rotate);
                check("registry epoch drift read "+at+" simultaneous trust rotation "+rotate,
                    f.prepare().isEmpty() && f.identities.get()==at && f.snapshots.get()==at
                        && f.data.receipt.opened==(at==2?0:1));
            }
        }
    }

    static int runChecks() throws Exception {
        checks = 0;
        checkValidContext();
        checkTrustReadFaults();
        checkIndependentSources();
        checkRepeatedSourceFailures();
        System.out.println("TRUSTED CONTEXT JAVA PASS: "+checks+" checks; real signed trust; simulated JDBC; no permit");
        return checks;
    }

    public static void main(String[] args) throws Exception { runChecks(); }
}

package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.AuthorityObservation;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.IssuedCandidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Journal;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Reservation;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.TrustView;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Result;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Assurance;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Authority;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Identity;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Query;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Response;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import java.security.PublicKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import ru.safeai.attestation.LabIssuerCoreTransit;

/** Disposable test-only bridge to the actual existing issuer core. Never returns an envelope. */
public final class LabPermitIssuerCoreProbe {
    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final String EMPTY = "00".repeat(64);
    private static final HexFormat HEX = HexFormat.of();
    private static final String KEY_ID = "lab-issuer-core";
    private static int checks;

    private LabPermitIssuerCoreProbe() { }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
        System.out.println("PASS ISSUER CORE " + label);
    }

    private static byte[] signedResponse(KeyPair key, byte[] bytes, String prefix) {
        byte[] signature = HEX.parseHex(sign(key, bytes));
        return ("{\"data\":{\"signature\":\"" + prefix + java.util.Base64.getEncoder().encodeToString(signature)
            + "\"}}").getBytes(StandardCharsets.US_ASCII);
    }

    private static LabIssuerCoreTransit adapter(Fixture f, LabIssuerCoreTransit.Transport transport) {
        return new LabIssuerCoreTransit(f.keys.get(Purpose.PERMIT).getPublic(), transport);
    }

    private static ChatExecutionPermitIssuer.Signer signer(LabIssuerCoreTransit adapter) {
        return request -> adapter.sign(request.bytes());
    }

    static boolean verified(Fixture f, IssuedCandidate candidate) {
        return candidate.proofs().size() == 4 && candidate.reservation().references().size() == 11
            && candidate.proofs().getLast().keyId().equals(KEY_ID)
            && f.store.verify(f.view.snapshot(), f.view.pin(), candidate.envelope(), candidate.proofs(),
                candidate.envelope().binding()) == Result.VERIFIED_ENVELOPE_ONLY;
    }

    private static void offline() throws Exception {
        var f = new Fixture();
        var calls = new AtomicInteger();
        var adapter = adapter(f, bytes -> {
            calls.incrementAndGet();
            return signedResponse(f.keys.get(Purpose.PERMIT), bytes, "vault:v1:");
        });
        var result = f.issue(signer(adapter)).orElseThrow();
        check(verified(f, result) && calls.get() == 1 && f.journal.commits.get() == 1,
            "actual core verifies four proofs after one reservation and one external signature");
        check(f.issue(signer(adapter)).isEmpty() && calls.get() == 1, "same references rejected before KMS");
        try {
            adapter.sign(new byte[0]);
            throw new AssertionError("adapter reuse");
        } catch (IllegalStateException expected) { check(calls.get() == 1, "adapter single attempt"); }
        var bad = new Fixture();
        var never = new AtomicInteger();
        var deny = adapter(bad, bytes -> { never.incrementAndGet(); throw new IOException("unexpected"); });
        var proofs = new ArrayList<>(bad.proofs());
        var p = proofs.getFirst();
        proofs.set(0, new Proof(p.purpose(), p.keyId(), p.nonce(), p.issuedAt(), p.expiresAt(),
            sign(bad.keys.get(Purpose.IDENTITY), "SAFEAI_LAB_SOURCE_EVIDENCE_V3_SIGNED_COMMITMENT_V1"
                .getBytes(StandardCharsets.US_ASCII))));
        check(bad.service(signer(deny)).issue(bad.candidate, proofs).isEmpty() && never.get() == 0
            && bad.fetches.get() == 0 && bad.journal.commits.get() == 0, "foreign-domain signature with correct key denied before sources and reservation");
        bad.reserve = r -> false;
        check(bad.issue(signer(deny)).isEmpty() && never.get() == 0, "reservation denied before KMS");
        bad.reserve = r -> { bad.journal.reserve(r); throw new SQLException("ambiguous reservation"); };
        check(bad.issue(signer(deny)).isEmpty() && never.get() == 0 && bad.journal.commits.get() == 1,
            "ambiguous commit never signs");
        var lost = new Fixture();
        var attempts = new AtomicInteger();
        var timeout = adapter(lost, bytes -> { attempts.incrementAndGet(); throw new IOException("lost reply"); });
        check(lost.issue(signer(timeout)).isEmpty() && lost.journal.commits.get() == 1 && attempts.get() == 1,
            "uncertain signing burns reservation");
        check(lost.issue(signer(timeout)).isEmpty() && attempts.get() == 1, "uncertain signing has no retry");
        var wrong = new Fixture();
        check(wrong.issue(signer(adapter(wrong, bytes -> signedResponse(wrong.keys.get(Purpose.IDENTITY),
            bytes, "vault:v1:")))).isEmpty() && wrong.journal.commits.get() == 1, "wrong purpose key rejected");
        var version = new Fixture();
        check(version.issue(signer(adapter(version, bytes -> signedResponse(version.keys.get(Purpose.PERMIT),
            bytes, "vault:v2:")))).isEmpty(), "wrong KMS version rejected");
        var drift = new Fixture();
        check(drift.issue(signer(adapter(drift, bytes -> {
            drift.changed = true;
            return signedResponse(drift.keys.get(Purpose.PERMIT), bytes, "vault:v1:");
        }))).isEmpty() && drift.journal.commits.get() == 1, "inventory drift after KMS denies");
        var revoke = new Fixture();
        check(revoke.issue(signer(adapter(revoke, bytes -> {
            revoke.authority = (r, o, a) -> Optional.empty();
            return signedResponse(revoke.keys.get(Purpose.PERMIT), bytes, "vault:v1:");
        }))).isEmpty(), "authority lost after KMS denies");
        var trust = new Fixture();
        check(trust.issue(signer(adapter(trust, bytes -> {
            trust.view = null;
            return signedResponse(trust.keys.get(Purpose.PERMIT), bytes, "vault:v1:");
        }))).isEmpty(), "trust lost after KMS denies");
        var late = new Fixture();
        check(late.issue(signer(adapter(late, bytes -> {
            late.clock.now = NOW.plusSeconds(15);
            return signedResponse(late.keys.get(Purpose.PERMIT), bytes, "vault:v1:");
        }))).isEmpty(), "source query deadline after KMS denies");
        var clock = new Fixture();
        clock.clock.now = NOW.plusSeconds(1);
        check(clock.issue(signer(adapter(clock, bytes -> {
            clock.clock.now = NOW;
            return signedResponse(clock.keys.get(Purpose.PERMIT), bytes, "vault:v1:");
        }))).isEmpty(), "clock rollback after KMS denies");
        var mismatch = new Fixture();
        check(mismatch.issue(signer(adapter(mismatch, bytes -> signedResponse(mismatch.keys.get(Purpose.PERMIT),
            java.util.Arrays.copyOf(bytes, bytes.length + 1), "vault:v1:")))).isEmpty(), "different canonical bytes denied");
        var malformed = new Fixture();
        check(malformed.issue(signer(adapter(malformed, bytes -> "{\"data\":{},\"data\":{}}".getBytes(StandardCharsets.US_ASCII))))
            .isEmpty(), "duplicate JSON fields denied");
        var unsigned = new Fixture();
        var unsignedCalls = new AtomicInteger();
        var invalidAdapter = adapter(unsigned, bytes -> { unsignedCalls.incrementAndGet(); return new byte[0]; });
        try {
            invalidAdapter.sign("SAFEAI_LAB_PERMIT_TRANSIT_BOUNDARY_PROBE_V1".getBytes(StandardCharsets.US_ASCII));
            throw new AssertionError("invalid domain accepted");
        } catch (IllegalStateException expected) { check(unsignedCalls.get() == 0, "foreign domain denied before transport"); }
        if (checks != 18) throw new AssertionError("offline check count: " + checks);
        System.out.println("ISSUER CORE OFFLINE PASS: 18 checks; actual core; simulated sources and journal; no released PERMIT");
    }

    private static void live(int port, String pin) throws Exception {
        String token = new String(System.in.readNBytes(1025), StandardCharsets.US_ASCII);
        var key = LabIssuerCoreTransit.pinnedKey(pin);
        var f = new Fixture(key);
        check(!f.keys.containsKey(Purpose.PERMIT), "no local permit private key");
        var transport = LabIssuerCoreTransit.loopback(port, token);
        var adapter = new LabIssuerCoreTransit(key, transport);
        f.clock.tickStart = System.nanoTime();
        var result = f.issue(signer(adapter)).orElseThrow();
        check(verified(f, result) && f.journal.commits.get() == 1 && f.signs.get() == 1,
            "actual core verifies test envelope with external OpenBao signature");
        check(f.issue(signer(adapter)).isEmpty() && f.signs.get() == 1, "replay rejected by simulated reservation");
        System.out.println("ISSUER CORE LIVE JAVA PASS: isolated key; canonical test envelope verified; no released PERMIT");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("offline")) offline();
        else if (args.length == 3 && args[0].equals("live")) live(Integer.parseInt(args[1]), args[2]);
        else throw new IllegalArgumentException("Only disposable lab modes allowed");
    }

    static final class MutableClock extends Clock {
        volatile Instant now = NOW;
        long tickStart;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return tickStart == 0 ? now : now.plusNanos(System.nanoTime() - tickStart); }
    }

    /** Test double only. The production journal must enforce equivalent durable uniqueness. */
    private static final class TestJournal implements Journal {
        final Set<UUID> ids = new HashSet<>();
        final AtomicInteger commits = new AtomicInteger();
        @Override public synchronized boolean reserve(Reservation reservation) {
            if (reservation.references().stream().anyMatch(ids::contains)) return false;
            ids.addAll(reservation.references());
            commits.incrementAndGet();
            return true;
        }
    }

    static final class Fixture {
        final UUID deployment = UUID.randomUUID(), org = UUID.randomUUID(), owner = UUID.randomUUID(),
            chat = UUID.randomUUID(), request = UUID.randomUUID(), reviewer = UUID.randomUUID(),
            approver = UUID.randomUUID(), message = UUID.randomUUID(), grant = UUID.randomUUID();
        UUID ownerEvent = UUID.randomUUID();
        final UUID approverEvent = UUID.randomUUID();
        final MutableClock clock = new MutableClock();
        final Instant base;
        final EnumMap<Purpose, KeyPair> keys = new EnumMap<>(Purpose.class);
        final ChatExecutionTrustStore store;
        final TestJournal journal = new TestJournal();
        final AtomicInteger signs = new AtomicInteger(), fetches = new AtomicInteger();
        TrustView view;
        Candidate candidate;
        boolean changed;
        Journal reserve = journal;
        ChatExecutionSourceEvidence.Source source = this::response;
        ChatExecutionAuthorityAttestor.Lookup authority = (r, o, a) -> Optional.of(observed(grant, 1, 7));

        Fixture() throws Exception { this(null); }
        Fixture(PublicKey external) throws Exception { this(external, NOW); }
        Fixture(PublicKey external, Instant base) throws Exception {
            this.base = base;
            clock.now = base;
            var generator = KeyPairGenerator.getInstance("Ed25519");
            var root = generator.generateKeyPair();
            var entries = new ArrayList<KeyEntry>();
            for (Purpose purpose : Purpose.values()) {
                PublicKey publicKey;
                if (purpose == Purpose.PERMIT && external != null) {
                    publicKey = external;
                } else {
                    var key = generator.generateKeyPair();
                    keys.put(purpose, key);
                    publicKey = key.getPublic();
                }
                entries.add(new KeyEntry(purpose, purpose == Purpose.PERMIT ? KEY_ID : purpose.name(),
                    HEX.formatHex(publicKey.getEncoded()), base.minusSeconds(60), base.plusSeconds(600), false));
            }
            var snapshot = new Snapshot(deployment, 1, base.minusSeconds(60), base.plusSeconds(600), entries);
            view = new TrustView(new SignedSnapshot(snapshot, sign(root, ChatExecutionTrustStore.canonicalBytes(snapshot))),
                new ExternalPin(deployment, 1, ChatExecutionTrustStore.snapshotDigest(snapshot)));
            store = new ChatExecutionTrustStore(deployment, HEX.formatHex(root.getPublic().getEncoded()),
                HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(root.getPublic().getEncoded())), clock);
            candidate = prepare();
        }
        Candidate prepare() {
            return new ChatExecutionIndependentEvidence(clock, store).prepare(observation(),
                new AuthorityObservation(org, approver, 4, 5, 7, 8, true)).orElseThrow();
        }
        ChatExecutionInventoryReader.Observation observation() {
            var scope = new ChatExecutionFrozenManifest.Scope(UUID.randomUUID(), request, org, owner, chat,
                1, 1, "a".repeat(64));
            var binding = new ChatExecutionAssessment.Binding(request, org, owner, chat, 1, 1, 1, 1,
                reviewer, 2, 3, 5, 6, "a".repeat(64));
            return new ChatExecutionInventoryReader.Observation(binding,
                new ChatExecutionFrozenManifest(scope, changed ? List.of() : List.of(message), List.of()));
        }
        ChatExecutionAuthorityReader.Observation observed(UUID grantId, long revision, long epoch) {
            var b = candidate.envelope().binding();
            return new ChatExecutionAuthorityReader.Observation(request, org, approver, grantId, revision,
                base.plusSeconds(600), clock.instant(), owner, reviewer, chat, b.caseVersion(), b.resourceVersion(),
                b.reviewVersion(), candidate.holdRevision(), b.ownerTokenVersion(), b.reviewerTokenVersion(),
                b.approverTokenVersion(), b.organizationAuthVersion(), b.policyVersion(), epoch, b.allHoldsEpoch(),
                b.intakeDigest());
        }
        List<Proof> proofs() {
            return proofs(ChatExecutionPermitVerifier.Profile.HISTORICAL, candidate.envelope().issuedAt());
        }
        List<Proof> confirmedProofs() {
            return proofs(ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND, clock.instant());
        }
        List<Proof> proofs(ChatExecutionPermitVerifier.Profile profile, Instant issuedAt) {
            var result = new ArrayList<Proof>();
            var e = candidate.envelope();
            for (Purpose p : Purpose.values()) {
                if (p == Purpose.PERMIT) continue;
                UUID nonce = UUID.randomUUID();
                result.add(new Proof(p, p.name(), nonce, issuedAt, e.expiresAt(), sign(keys.get(p),
                    ChatExecutionPermitVerifier.signingBytes(e, p, p.name(), nonce, issuedAt, e.expiresAt(), profile))));
            }
            return result;
        }
        Response response(Query q) {
            var at = clock.instant();
            var auth = q.candidate().envelope().issuedAt();
            var i = new Identity(ownerEvent, auth, approverEvent, auth, Assurance.PHISHING_RESISTANT_MFA,
                at, Purpose.IDENTITY.name(), EMPTY);
            i = new Identity(i.ownerEvent(), i.ownerAuthenticatedAt(), i.approverEvent(), i.approverAuthenticatedAt(),
                i.assurance(), i.signedAt(), i.keyId(), sign(keys.get(Purpose.IDENTITY), ChatExecutionSourceEvidence.identityBytes(q, i)));
            var a = new Authority(grant, 1, at, base.plusSeconds(600), Purpose.INDEPENDENT_DECISION.name(), EMPTY);
            a = new Authority(a.grantId(), a.grantRevision(), a.observedAt(), a.grantExpiresAt(), a.keyId(),
                sign(keys.get(Purpose.INDEPENDENT_DECISION), ChatExecutionSourceEvidence.authorityBytes(q, i, a)));
            return new Response(i, a);
        }
        ChatExecutionPermitIssuer service(ChatExecutionPermitIssuer.Signer external) {
            var confirmed = new java.util.concurrent.atomic.AtomicBoolean();
            return new ChatExecutionPermitIssuer(clock, store, () -> view, q -> {
                fetches.incrementAndGet(); return source.fetch(q);
            }, (r, o, a) -> authority.observe(r, o, a), this::observation, r -> {
                boolean committed = reserve.reserve(r);
                if (committed) confirmed.set(true);
                return committed;
            }, req -> {
                if (!confirmed.get()) throw new AssertionError("reservation precedes signing");
                signs.incrementAndGet();
                return external.sign(req);
            });
        }
        Optional<IssuedCandidate> issue(ChatExecutionPermitIssuer.Signer external) {
            return service(external).issue(candidate, proofs());
        }
    }

    private static String sign(KeyPair key, byte[] bytes) {
        try {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key.getPrivate());
            signer.update(bytes);
            return HEX.formatHex(signer.sign());
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }
}

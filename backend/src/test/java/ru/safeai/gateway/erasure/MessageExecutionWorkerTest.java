package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageExecutionResourceReader.*;
import static ru.safeai.gateway.erasure.MessageExecutionWorker.Outcome.*;

class MessageExecutionWorkerTest {
    @TempDir Path temp;
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static UUID id() { return UUID.randomUUID(); }

    private final class Scenario {
        final MessageTrustChecks.Fixture f;
        final MessageExecutionWorker worker;
        final Binding binding;
        final Resource original;
        Resource resource;
        Instant approved = NOW.minusSeconds(2);
        Instant observed = NOW;
        boolean revoked, rotate, loseAck, missing, issuerUnavailable;
        int reads, opens, applies, commits, rollbacks, closes;

        Scenario() throws Exception {
            original = new Resource(new Selector(id(),id(),id(),Scope.MESSAGE_CONTENT),id(),
                    new MessageExecutionResourceReader.Versions(2,4,7,8,9,10,11),
                    new Dependencies(null,0,0,0,0,0,0,false),"11".repeat(32));
            resource = original;
            var key = original.selector();
            binding = new Binding(id(),id(),id(),id(),key.tenant(),original.owner(),key.chat(),key.message(),
                    key.scope(),id(),id(),new MessageExecutionPermitVerifier.Versions(1,2,3,4,5,6,7,8,9,10),
                    "22".repeat(32),MessageExecutionWorker.manifest(original),"33".repeat(32));
            f = new MessageTrustChecks.Fixture(temp,binding,id(),NOW);
            var e = f.envelope;
            var identity = MessageIdentityChecks.fixture(binding,e.permitId(),e.issuedAt(),e.expiresAt(),NOW);
            worker = new MessageExecutionWorker(binding.deploymentId(),f.clock,f.guard(),identity,
                    (issued, frame, hash) -> !issuerUnavailable && issued.equals(e)
                            && hash.equals(permitCommitment(e,f.proofs)),
                    operation -> {
                        assertEquals(binding.operationId(),operation);
                        reads++;
                        if (revoked && reads>1) return Optional.empty();
                        return Optional.of(new MessageReviewReader.Observation(binding,e.permitId(),
                                original.privateDigest(),11,approved,NOW,NOW.plusSeconds(120)));
                    }, selector -> {
                        assertEquals(key,selector);
                        return Optional.of(new Observation(resource,observed));
                    }, (envelope, proofs) -> new SimulatedTransaction());
        }

        MessageExecutionWorker.Outcome run() {
            var outcome = worker.execute(f.envelope, f.proofs);
            assertEquals(opens, closes, "Worker must close each transaction exactly once");
            return outcome;
        }

        private final class SimulatedTransaction implements MessageExecutionWorker.Transaction {
            private boolean committed;

            SimulatedTransaction() { opens++; }
            @Override public boolean lock() { return true; }
            @Override public boolean apply() throws Exception {
                applies++;
                if (rotate) f.rotate();
                return true;
            }
            @Override public void commit() throws Exception {
                commits++;
                if (!missing) f.committed();
                committed = true;
                if (loseAck) throw new java.sql.SQLException();
            }
            @Override public void close() {
                closes++;
                if (!committed) rollbacks++;
            }
        }
    }

    @Test void enforcesIndependentInputs() throws Exception {
        var s = new Scenario();
        assertEquals(DENIED,s.worker.execute(s.f.envelope,List.of()));
        s.issuerUnavailable = true;
        assertEquals(DENIED,s.run());
        s.issuerUnavailable = false;
        s.approved = NOW;
        assertEquals(DENIED,s.run());
        s.approved = NOW.minusSeconds(2);
        s.observed = NOW.minusSeconds(5);
        assertEquals(DENIED,s.run());
        s.observed = NOW;
        var r = s.original;
        s.resource = new Resource(r.selector(),r.owner(),r.versions(),r.dependencies(),"ff".repeat(32));
        assertEquals(DENIED,s.run());
        s.resource = new Resource(r.selector(),r.owner(),r.versions(),
                new Dependencies(null,1,0,0,0,0,0,false),r.privateDigest());
        assertEquals(DENIED,s.run());
        s.resource = r;
        assertEquals(0,s.opens);
        assertEquals(LOCAL_CONTENT_MASKED,s.run());
        assertEquals(DENIED,s.run());
        assertEquals(1,s.opens);
        assertEquals(1,s.commits);
        assertEquals(0,s.rollbacks);
    }

    @Test void rollbackAndRotationBurnAttempt() throws Exception {
        var held = new Scenario();
        held.revoked = true;
        assertEquals(DENIED,held.run());
        assertEquals(1,held.rollbacks);
        assertEquals(0,held.applies);
        held.revoked = false;
        assertEquals(DENIED,held.run());
        assertEquals(1,held.opens);
        var rotated = new Scenario();
        rotated.rotate = true;
        assertEquals(DENIED,rotated.run());
        assertEquals(1,rotated.applies);
        assertEquals(1,rotated.rollbacks);
        assertEquals(0,rotated.commits);
    }

    @Test void uncertainCommitOnlyReconciles() throws Exception {
        for (boolean missing : List.of(true,false)) {
            var s = new Scenario();
            s.loseAck = !missing;
            s.missing = missing;
            assertEquals(UNKNOWN,s.run());
            assertEquals(DENIED,s.run());
            if (missing) {
                assertEquals(UNKNOWN,s.worker.reconcile(s.f.envelope,s.f.proofs));
                s.f.committed();
            }
            assertEquals(LOCAL_CONTENT_MASKED,s.worker.reconcile(s.f.envelope,s.f.proofs));
            assertEquals(1,s.applies);
            assertEquals(1,s.commits);
            assertEquals(0,s.rollbacks);
        }
    }
}

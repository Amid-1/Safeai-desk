# 3e.1 — External Trust Witness response contract

Laboratory verifier only. Production HOLD. No released PERMIT.

The 3d restore suite can compare database dumps to a checkpoint retained by its
launcher. A reader starting with a rolled-back snapshot and its matching pin can
still authenticate the old snapshot. This stage exercises an additional independent
comparison. It leaves 3d runtime paths unchanged.

## Inputs and comparison

The trusted verifier configuration provides a deployment UUID, a dedicated
Ed25519 witness public key in canonical SPKI hex, its SHA-256 fingerprint and
the separately configured trust root. The test publisher alone holds the private
key. Production provisioning, key rotation and separation from ALL purpose keys
are outside this contract.

Each read sends only the deployment ID and 32 random bytes. The witness chooses
its own current head. An independent observer must supply the measured Head,
including the exact trust pin, positive checkpoint sequence and the separate
Backend and Attestation SHA-256 digests. Equality includes every field. The
verifier itself does not measure databases, authenticate the trust snapshot or
create a consistent cross-database snapshot. Those are independent prerequisites.

The signed body concatenates the following without separators or length fields.
Integers use Java ByteBuffer big-endian encoding.

1. ASCII SAFEAI_EXTERNAL_TRUST_WITNESS_LAB_V1
2. UUID as two 64-bit words, then the 32 challenge bytes
3. Positive signed 64-bit sequence and trust revision
4. Three 32-byte digests in order of trust snapshot, Backend, Attestation
5. Issued and expiry instants, each signed 64-bit epoch seconds and 32-bit
   nanoseconds in [0, 1000000000)

Append the 64-byte raw Ed25519 signature. The reader requires an exact length.
The response must be issued during the observation. This intentionally assumes
aligned clocks in the lab. Delays count against the signed window, the supplied
ceiling and a 15-second local cap. Equality at expiry fails. The Source adapter
must bound transport time and response size before allocation. No transport
adapter is provided in this stage.

A valid, fresh but mismatching response still advances the local observed floor.
A lower sequence, a conflicting head at equal sequence, a decreasing trust
revision or conflicting digest at equal revision permanently blocks that reader.
Transport failures deny the comparison. The caller must abandon the attempt.
There is no cached success. A boolean comparison confers no authority.

## Acceptance and outstanding work

The autonomous runner and JUnit must each report exactly 67 checks. The report
gate verifies the marker, source inventory and coverage, including previous
floors. Fixtures use real signatures with a simulated source. Tests exercise a
root-signed old snapshot plus its matching pin, mixed database generations,
challenge replay, conflicting responses, deadlines and interruptions.

The high-water mark exists only in this reader instance. A new reader relies
on the external source retaining its latest head. Joint rollback of the
witness and the measured data is outside what this stage detects.

Next, implement a separately administered durable monotonic store with atomic
compare-and-advance, recovery and authenticated publishing. Exercise concurrent
writers and restart against old and mixed restores. Define the measurement and
publication boundary around journal mutations before connecting fresh witness
reads to all four signing checkpoints. Keep the signer disabled in production.

# Oracle: fork on Memgraph vs upstream on Neo4j

Plan: `migrations_fork_plan.md` §2, §8 gate G, §9 (kept outside this repo).

- `run_oracle.sh [--done m1,s2,s3] [--no-seq] [scenario ...]`: runs each scenario with the upstream CLI on Neo4j
  Enterprise (skipped when the scenario has `expected.yaml`) and with this tree's CLI on a fresh Memgraph, then
  `compare.py` and the unchanged-Neo4j-path sequence. Build core + cli first. Results: `out/` (ignored).
- `compare.py out --self-test`: needs a finished run; each scenario's `ablation.yaml` must be told apart.
- `expected_red.yaml`: scenarios red until a lane lands. `mutants.yaml`: mutant → scenario that must go red.
- Scenario: `neo4j/` scripts (both sides unless `memgraph/` exists), `steps.yaml` (cmd, args, setup Cypher,
  appended lines, `output_contains`, `hook`), optional `expected.yaml` with a `divergence:` reason, `ablation.yaml`.
- `hook:` (Memgraph side): `hook_proxy.py` sits between the fork CLI and Memgraph and runs foreign-session
  statements at a fixed point (`after_commit_of`, `before`) or holds a foreign transaction open (`hold_tx_from`);
  a step whose hook did not fire is red. Hook scenarios carry a hand-written `expected.yaml`.
- End state per step: exit 0/1; history (version, checksum equals the side's local script, REPEATED count);
  schema (kind, label, properties, type), names and tool objects excluded, Neo4j NODE KEY = unique + existence
  parts; data per label set (count, sorted property maps); lock node count.
- `unchanged/`: F1 command sequence on Neo4j; `neo4j_seq.expected` is the upstream CLI's output.

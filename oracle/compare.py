"""Compare oracle end states: expected (Neo4j + upstream CLI, or a hand-written expected.yaml) vs actual (Memgraph + fork).

compare.py <out dir> [--done m1,s2,...] [--no-node-key-normalization] [scenario ...]
    Prints one line per scenario (GREEN/RED + first difference), then the red set against oracle/expected_red.yaml.
    Exit 0 only when the red set equals the expected red set for the given --done lanes.
compare.py <out dir> --self-test
    Fails when the comparator cannot tell a scenario's expected state from its ablation (ablation.yaml), or when the
    node key normalization or the name exclusion does not hold.
"""
import argparse
import copy
import json
import pathlib
import sys

import yaml

ORACLE = pathlib.Path(__file__).resolve().parent
SCENARIOS = ORACLE / "scenarios"
TOOL_PREFIX = "__Neo4jMigration"
TOOL_REL_TYPES = ("MIGRATED_TO", "REPEATED")  # the tool's history relationships (it indexes REPEATED.at)
COMPARED = ("exit", "history", "orphans", "schema", "data", "lock")


def as_list(props):
    if props is None:
        return []
    return [props] if isinstance(props, str) else list(props)


def normalize_row(row, node_key_normalization=True):
    """One raw SHOW row -> list of (kind, label, properties, extra). Names never enter the identity."""
    label, props = row.get("label"), as_list(row.get("props"))
    t = row["type"]
    on_relationship = row.get("entity") == "RELATIONSHIP" or str(t).startswith("edge-type")
    if label and (str(label).startswith(TOOL_PREFIX) or (on_relationship and label in TOOL_REL_TYPES)):
        return []
    if row["src"] == "trigger":
        return [("trigger", label, [], None)]
    if row["src"] == "index":
        if t in ("label+property", "RANGE") and row.get("entity", "NODE") == "NODE":
            return [("index", label, props, None)]
        if t == "label":
            return [("label_index", label, [], None)]
        return [(f"index:{t.lower()}:{row.get('entity', '')}", label, props, None)]
    # constraints
    if t in ("unique", "NODE_PROPERTY_UNIQUENESS"):
        return [("unique", label, props, None)]
    if t in ("exists", "NODE_PROPERTY_EXISTENCE"):
        return [("exists", label, props, None)]
    if t == "NODE_KEY" and node_key_normalization:
        return [("unique", label, props, None)] + [("exists", label, [p], None) for p in props]
    if t in ("data_type", "NODE_PROPERTY_TYPE"):
        return [("type", label, props, str(row.get("data_type")).upper())]
    return [(f"constraint:{t}", label, props, row.get("data_type"))]


def normalize_schema(rows, node_key_normalization=True):
    out = set()
    for row in rows:
        for kind, label, props, extra in normalize_row(row, node_key_normalization):
            out.add((kind, label, tuple(props), extra))
    return sorted(out, key=repr)


def normalize_state(state, node_key_normalization=True):
    s = {k: copy.deepcopy(state.get(k)) for k in COMPARED}
    if state.get("schema_normalized") is not None:  # hand-written expectations list normalized tuples directly
        s["schema"] = sorted({(r[0], r[1], tuple(r[2]), r[3] if len(r) > 3 else None)
                              for r in state["schema_normalized"]}, key=repr)
    else:
        s["schema"] = normalize_schema(state.get("schema") or [], node_key_normalization)
    s["history"] = [(h["version"], h["checksum_local"], h["repeated"]) for h in state.get("history") or []]
    s["orphans"] = state.get("orphans") or []
    s["data"] = {k: (v["count"], tuple(v["props"])) for k, v in (state.get("data") or {}).items()}
    s["lock"] = state.get("lock") or 0
    return s


def step_checks(name):
    """-> ({step: output text}, {step: hook event}) from steps.yaml; they apply to the Memgraph side."""
    steps = yaml.safe_load((SCENARIOS / name / "steps.yaml").read_text())["steps"]
    outputs = {i: s["output_contains"] for i, s in enumerate(steps) if s.get("output_contains")}
    hooks = {i: ("released" if "hold_tx_from" in s["hook"] else "fired") for i, s in enumerate(steps) if s.get("hook")}
    return outputs, hooks


def first_difference(expected_states, actual_states, output_checks=None):
    if len(expected_states) != len(actual_states):
        return f"step count {len(expected_states)} != {len(actual_states)}"
    for i, (e, a) in enumerate(zip(expected_states, actual_states)):
        for key in COMPARED:
            if e[key] != a[key]:
                return f"step {i} {key}: expected {e[key]} got {a[key]}"
    for i, needle in (output_checks or {}).items():
        if needle not in "\n".join(actual_states[i].get("output_raw", [])):
            return f"step {i} output: missing {needle!r}"
    return None


def load_expected(name, out_dir):
    """-> (raw expected states, output checks, source)."""
    hand = SCENARIOS / name / "expected.yaml"
    if hand.exists():
        spec = yaml.safe_load(hand.read_text())
        assert spec.get("divergence"), f"{hand}: a hand-written expectation needs a divergence: reason"
        checks = {i: s["output_contains"] for i, s in enumerate(spec["steps"]) if s.get("output_contains")}
        return spec["steps"], checks, "expected.yaml"
    path = out_dir / "neo4j" / f"{name}.json"
    if not path.exists():
        return None, None, "missing neo4j run"
    return json.loads(path.read_text())["states"], {}, "neo4j"


def compare_one(name, out_dir, node_key_normalization=True):
    expected, checks, source = load_expected(name, out_dir)
    path = out_dir / "memgraph" / f"{name}.json"
    if expected is None or not path.exists():
        return f"no result ({source if expected is None else 'missing memgraph run'})"
    actual_raw = json.loads(path.read_text())["states"]
    exp = [normalize_state(s, node_key_normalization) for s in expected]
    act = [normalize_state(s, node_key_normalization) for s in actual_raw]
    for s, raw in zip(act, actual_raw):
        s["output_raw"] = raw.get("output", [])
    outputs, hooks = step_checks(name)
    for i, want in hooks.items():
        if i < len(actual_raw) and want not in actual_raw[i].get("hook", []):
            return f"step {i} hook: no '{want}' event (got {actual_raw[i].get('hook', [])})"
    return first_difference(exp, act, {**checks, **outputs})


def expected_red(done):
    spec = yaml.safe_load((ORACLE / "expected_red.yaml").read_text())
    return {name for name, blockers in spec["red_until"].items() if set(blockers) - done}


def apply_ablation(states, ablation):
    states = copy.deepcopy(states)
    s = states[ablation.get("step", len(states) - 1)]
    for key, value in ablation.get("set", {}).items():
        s[key] = [tuple(h) for h in value] if key == "history" else value
    if "schema_add" in ablation or "schema_remove" in ablation:
        rows = {tuple(r[:2]) + (tuple(r[2]),) + (r[3] if len(r) > 3 else None,) for r in s["schema"]}
        rows |= {(r[0], r[1], tuple(r[2]), r[3] if len(r) > 3 else None) for r in ablation.get("schema_add", [])}
        rows -= {(r[0], r[1], tuple(r[2]), r[3] if len(r) > 3 else None) for r in ablation.get("schema_remove", [])}
        s["schema"] = sorted(rows, key=repr)
    for label, value in ablation.get("data_set", {}).items():
        if value is None:
            s["data"].pop(label, None)
        else:
            s["data"][label] = (value["count"], tuple(value["props"]))
    return states


def self_test(out_dir, names):
    failures = []
    # Node key normalization: Neo4j's NODE KEY row equals Memgraph's unique + existence parts; without it, they differ.
    neo_row = [{"src": "constraint", "type": "NODE_KEY", "label": "K", "props": ["a", "b"]}]
    mg_rows = [{"src": "constraint", "type": "unique", "label": "K", "props": ["a", "b"]},
               {"src": "constraint", "type": "exists", "label": "K", "props": "a"},
               {"src": "constraint", "type": "exists", "label": "K", "props": "b"}]
    if normalize_schema(neo_row) != normalize_schema(mg_rows):
        failures.append("node key normalization: NODE KEY row != unique + existence parts")
    if normalize_schema(neo_row, False) == normalize_schema(mg_rows, False):
        failures.append("node key normalization off: still equal (the switch does nothing)")
    if normalize_schema(neo_row) == normalize_schema(mg_rows[:2]):
        failures.append("node key normalization: a missing existence part is not seen")
    # Names are excluded; kinds, labels and properties are not.
    named = [{"src": "index", "type": "RANGE", "entity": "NODE", "label": "A", "props": ["p"], "name": "x"}]
    if normalize_schema(named) != normalize_schema([{"src": "index", "type": "label+property", "label": "A",
                                                     "props": ["p"]}]):
        failures.append("index identity: name or spelling leaks into the identity")
    if normalize_schema(named) == normalize_schema([{"src": "index", "type": "label+property", "label": "A",
                                                     "props": ["p", "q"]}]):
        failures.append("index identity: composite equals single")
    if normalize_schema([{"src": "index", "type": "label+property", "label": "__Neo4jMigration", "props": ["v"]}]):
        failures.append("tool objects are not removed")
    # Per scenario: the expected state must differ from its ablation (the plausible wrong end state).
    for name in names:
        expected, _, source = load_expected(name, out_dir)
        abl_path = SCENARIOS / name / "ablation.yaml"
        if expected is None:
            failures.append(f"{name}: no expected state ({source})")
            continue
        if not abl_path.exists():
            failures.append(f"{name}: no ablation.yaml")
            continue
        exp = [normalize_state(s) for s in expected]
        if first_difference(exp, copy.deepcopy(exp)) is not None:
            failures.append(f"{name}: expected state differs from itself")
        for ablation in yaml.safe_load(abl_path.read_text())["ablations"]:
            wrong = apply_ablation(exp, ablation)
            if first_difference(exp, wrong) is None:
                failures.append(f"{name}: ablation '{ablation['why']}' is indistinguishable from expected")
    for f in failures:
        print("SELF-TEST FAIL", f)
    print(f"self-test: {len(names)} scenarios, {len(failures)} failures")
    return not failures


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out_dir", type=pathlib.Path)
    ap.add_argument("scenarios", nargs="*")
    ap.add_argument("--done", default="", help="comma-separated lanes already delivered (m1, s2, s3)")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--no-node-key-normalization", action="store_true", help="mutant (7)")
    args = ap.parse_intermixed_args()
    names = args.scenarios or sorted(p.name for p in SCENARIOS.iterdir() if (p / "steps.yaml").exists())
    if args.self_test:
        sys.exit(0 if self_test(args.out_dir, names) else 1)
    red = set()
    for name in names:
        diff = compare_one(name, args.out_dir, not args.no_node_key_normalization)
        print(f"{'RED  ' if diff else 'GREEN'} {name}{'  ' + diff if diff else ''}"[:400])
        if diff:
            red.add(name)
    want = expected_red({d for d in args.done.split(",") if d}) & set(names)
    print(f"red {len(red)}/{len(names)}: {' '.join(sorted(red))}")
    if red != want:
        print(f"RED SET MISMATCH. unexpected red: {sorted(red - want)}; expected red but green: {sorted(want - red)}")
        sys.exit(1)
    print("red set equals expected_red.yaml")


if __name__ == "__main__":
    main()

"""Run one oracle scenario on one database with one CLI and write its end states as JSON.

Usage: side.py <neo4j|memgraph> <bolt port> <cli dir> <checksum classes dir> <scenario dir> <work dir> <out json>
Every scenario starts from an empty database (the caller restarts or resets it). After each step the state is:
exit (0/1), history, schema (raw rows, normalized by compare.py), data, lock, output (not compared), hook events.
A step with `hook:` (Memgraph side only) runs the CLI through hook_proxy.py, which runs foreign-session statements
at a fixed point of the run.
"""
import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys

import neo4j
import yaml

TOOL_PREFIX = "__Neo4jMigration"


def run(driver, query):
    with driver.session() as session:
        result = session.run(query)
        data = result.data()
        result.consume()
        return data


def memgraph_schema(driver):
    rows = []
    for r in run(driver, "SHOW INDEX INFO"):
        rows.append({"src": "index", "type": r["index type"], "label": r["label"], "props": r["property"]})
    for r in run(driver, "SHOW CONSTRAINT INFO"):
        rows.append({"src": "constraint", "type": r["constraint type"], "label": r["label"], "props": r["properties"],
                     "data_type": r.get("data_type") or None})
    for r in run(driver, "SHOW TRIGGERS"):
        rows.append({"src": "trigger", "type": "trigger", "label": r["trigger name"], "props": None})
    return rows


def neo4j_schema(driver):
    rows = []
    for r in run(driver, "SHOW INDEXES YIELD type, entityType, labelsOrTypes, properties, owningConstraint"):
        if r["type"] == "LOOKUP" or r["owningConstraint"] is not None:
            continue
        rows.append({"src": "index", "type": r["type"], "entity": r["entityType"],
                     "label": (r["labelsOrTypes"] or [None])[0], "props": r["properties"]})
    for r in run(driver, "SHOW CONSTRAINTS YIELD type, entityType, labelsOrTypes, properties, propertyType"):
        rows.append({"src": "constraint", "type": r["type"], "entity": r["entityType"],
                     "label": (r["labelsOrTypes"] or [None])[0], "props": r["properties"],
                     "data_type": r["propertyType"]})
    return rows


def history(driver):
    nodes = {r["id"]: r for r in run(driver, f"MATCH (n:{TOOL_PREFIX}) RETURN id(n) AS id, n.version AS version, "
                                             "n.checksum AS checksum")}
    edges = {}
    for r in run(driver, f"MATCH (a:{TOOL_PREFIX})-[:MIGRATED_TO]->(b:{TOOL_PREFIX}) RETURN id(a) AS a, id(b) AS b "
                         "ORDER BY b"):
        edges.setdefault(r["a"], []).append(r["b"])
    repeated = {r["id"]: r["c"] for r in run(driver, f"MATCH (n:{TOOL_PREFIX})-[r:REPEATED]->() "
                                                     "RETURN id(n) AS id, count(r) AS c")}
    chain, seen = [], set()
    stack = [i for i, n in nodes.items() if n["version"] == "BASELINE"]
    while stack:
        i = stack.pop()
        if i in seen:
            continue
        seen.add(i)
        n = nodes[i]
        if n["version"] != "BASELINE":
            chain.append({"version": n["version"], "checksum": n["checksum"], "repeated": repeated.get(i, 0)})
        stack.extend(reversed(edges.get(i, [])))
    orphans = sorted(n["version"] for i, n in nodes.items() if i not in seen)
    return chain, orphans


def data(driver):
    groups = {}
    for r in run(driver, "MATCH (n) WHERE none(l IN labels(n) WHERE l STARTS WITH '__') "
                         "RETURN labels(n) AS l, properties(n) AS p"):
        key = ":".join(sorted(r["l"])) or "(none)"
        groups.setdefault(key, []).append(json.dumps(r["p"], sort_keys=True, default=str))
    rels = run(driver, "MATCH (a)-[r]->(b) WHERE none(l IN labels(a) WHERE l STARTS WITH '__') "
                       "AND none(l IN labels(b) WHERE l STARTS WITH '__') RETURN type(r) AS t, count(*) AS c")
    out = {k: {"count": len(v), "props": sorted(v)} for k, v in sorted(groups.items())}
    for r in rels:
        out[f"-[:{r['t']}]->"] = {"count": r["c"], "props": []}
    return out


def free_port():
    s = socket.socket()
    s.bind(("", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def start_hook(port, hook, work):
    """-> (proxy process, proxy port, event log path)."""
    log = pathlib.Path(work).parent / (pathlib.Path(work).name + ".hook.log")
    log.unlink(missing_ok=True)
    log.touch()
    proxy_port = free_port()
    proc = subprocess.Popen([sys.executable, "-I", str(pathlib.Path(__file__).with_name("hook_proxy.py")),
                             str(proxy_port), str(port), json.dumps(hook), str(log)],
                            stdout=subprocess.PIPE, text=True)
    if proc.stdout.readline().strip() != "READY":
        proc.kill()
        raise RuntimeError("hook proxy did not start")
    return proc, proxy_port, log


def local_checksums(cli_dir, classes_dir, work):
    files = sorted(str(p) for p in pathlib.Path(work).glob("*.cypher") if p.name[0] in "VR")
    if not files:
        return {}
    cp = f"{classes_dir}:{cli_dir}/lib/*"
    out = subprocess.run([f"{os.environ['JAVA_HOME']}/bin/java", "-cp", cp, "Checksum", *files],
                         capture_output=True, text=True, check=True).stdout
    sums = {}
    for line in out.splitlines():
        name, checksum = line.rsplit(" ", 1)
        version = pathlib.Path(name).name[1:].split("__", 1)[0]
        sums.setdefault(version, []).append(checksum)
    return sums


def main():
    side, port, cli_dir, classes_dir, scenario, work, out_path = sys.argv[1:]
    scenario = pathlib.Path(scenario)
    spec = yaml.safe_load((scenario / "steps.yaml").read_text())
    scripts = scenario / ("memgraph" if side == "memgraph" and (scenario / "memgraph").is_dir() else "neo4j")
    shutil.rmtree(work, ignore_errors=True)
    shutil.copytree(scripts, work)
    driver = neo4j.GraphDatabase.driver(f"bolt://localhost:{port}", auth=None, notifications_min_severity="OFF")
    schema = memgraph_schema if side == "memgraph" else neo4j_schema
    states = []
    for step in spec["steps"]:
        for edit in step.get("append", []):
            with open(pathlib.Path(work) / edit["file"], "a") as f:
                f.write(edit["text"].rstrip("\n") + "\n")
        for q in step.get(f"setup_{side}", step.get("setup", [])):
            run(driver, q)
        hook = step.get("hook") if side == "memgraph" else None
        proxy = None
        cli_port = port
        if hook:
            proxy, cli_port, hook_log = start_hook(port, hook, work)
        cmd = [f"{cli_dir}/bin/neo4j-migrations", "-a", f"bolt://localhost:{cli_port}", "-u", "neo4j", "-p", "x",
               "--location", f"file://{work}", *step.get("args", []), *step["cmd"]]
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=step.get("timeout", 120))
            code, output = proc.returncode, proc.stdout + proc.stderr
        except subprocess.TimeoutExpired as e:
            code, output = 124, f"TIMEOUT {e}"
        events = []
        if proxy:
            proxy.kill()
            proxy.wait()
            events = hook_log.read_text().splitlines()
        sums = local_checksums(cli_dir, classes_dir, work)
        chain, orphans = history(driver)
        for h in chain:
            h["checksum_local"] = h.pop("checksum") in sums.get(h["version"], [])
        states.append({"cmd": " ".join(step.get("args", []) + step["cmd"]), "exit": 0 if code == 0 else 1,
                       "history": chain, "orphans": orphans, "schema": schema(driver), "data": data(driver),
                       "lock": run(driver, "MATCH (l:__Neo4jMigrationsLock) RETURN count(l) AS c")[0]["c"], "hook": events,
                       "output": [l for l in output.splitlines() if l.strip() and not l.lstrip().startswith("at ")]})
    driver.close()
    pathlib.Path(out_path).write_text(json.dumps({"scenario": scenario.name, "side": side, "states": states}, indent=1))


if __name__ == "__main__":
    main()

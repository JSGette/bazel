"""Deterministic native Bazel fixtures. Creates new directories only."""
import argparse
import hashlib
import json
from pathlib import Path


def digest(data):
    return hashlib.sha256(data).hexdigest()


def create(root, size=16, no_root_build=False, added_package=False):
    root = Path(root).absolute()
    if not 1 <= size <= 4096:
        raise ValueError("size must be between 1 and 4096")
    root.mkdir(parents=True, exist_ok=False)
    sources = {}

    def write(name, text):
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        data = text.encode("utf-8")
        path.write_bytes(data)
        sources[name] = digest(data)

    def gen(name, srcs, out, command):
        return (
            "genrule(name = %r, srcs = %r, outs = [%r], cmd = %r)\n"
            % (name, srcs, out, command)
        )

    write("MODULE.bazel", 'module(name = "skywalker_fixture", version = "0.0.0")\n')
    write(".bazelversion", "9.3.2\n")
    if not no_root_build:
        write("BUILD.bazel", 'filegroup(name = "empty", srcs = [])\n')
    write("chain/seed.txt", "seed\n")
    chain = ""
    data = b"seed\n"
    for i in range(size):
        dep = "seed.txt" if i == 0 else ":n%d" % (i - 1)
        chain += gen("n%d" % i, [dep], "n%d.txt" % i,
                     "cat $(SRCS) > $@; printf 'n%d\\n' >> $@" % i)
        data += ("n%d\n" % i).encode()
    write("chain/BUILD.bazel", chain)
    diamond = gen("shared", [], "shared.txt", "printf 'shared\\n' > $@")
    for name in ("left", "right"):
        diamond += gen(name, [":shared"], name + ".txt", "cat $(SRCS) > $@")
    diamond += gen("top", [":left", ":right"], "top.txt", "cat $(SRCS) > $@")
    write("diamond/BUILD.bazel", diamond)
    write("unused/defs.bzl", """def _impl(ctx):
    needed = ctx.actions.declare_file(ctx.label.name + ".txt")
    unused = ctx.actions.declare_file(ctx.label.name + ".unused")
    ctx.actions.write(needed, "needed\\n")
    ctx.actions.run_shell(outputs = [unused], command = "exit 91")
    return [DefaultInfo(files = depset([needed]))]

requested_only = rule(implementation = _impl)
""")
    write("unused/BUILD.bazel", 'load(":defs.bzl", "requested_only")\nrequested_only(name = "requested")\n')
    expected = {
        "chain/n%d.txt" % (size - 1): digest(data),
        "diamond/top.txt": digest(b"shared\nshared\n"),
        "unused/requested.txt": digest(b"needed\n"),
    }
    recursive = dict(expected)
    producers = ["chain/n%d.txt" % i for i in range(size)] + [
        "diamond/shared.txt", "diamond/left.txt", "diamond/right.txt", "diamond/top.txt"]
    recursive_producers = list(producers)
    for i in range(size):
        package = "tree/p%04d" % i
        write(package + "/BUILD.bazel",
              gen("node", [], "node.txt", "printf 'p%04d\\n' > $@" % i))
        recursive[package + "/node.txt"] = digest(("p%04d\n" % i).encode())
        recursive_producers.append(package + "/node.txt")
    if added_package:
        write("tree/added/BUILD.bazel", gen("node", [], "node.txt", "printf 'added\\n' > $@"))
        recursive["tree/added/node.txt"] = digest(b"added\n")
        recursive_producers.append("tree/added/node.txt")
    write("excluded/BUILD.bazel", gen("must_not_execute", [], "bad.txt", "exit 92"))
    recursive_labels = ["//chain:n%d" % i for i in range(size)]
    recursive_labels += ["//diamond:" + name for name in ("left", "right", "shared", "top")]
    recursive_labels += ["//tree/p%04d:node" % i for i in range(size)]
    recursive_labels.append("//unused:requested")
    if added_package:
        recursive_labels.append("//tree/added:node")
    if not no_root_build:
        recursive_labels.append("//:empty")
    oracle = {
        "schema_version": 1,
        "size": size,
        "no_root_build": no_root_build,
        "added_package": added_package,
        "sources": sources,
        "cases": {
            "explicit": {
                "targets": ["//chain:n%d" % (size - 1), "//diamond:top", "//unused:requested"],
                "expected_labels": ["//chain:n%d" % (size - 1), "//diamond:top", "//unused:requested"],
                "outputs": expected,
                "producer_outputs": producers,
            },
            "recursive_exclusion": {
                "targets": ["//...", "-//excluded/..."],
                "expected_labels": sorted(recursive_labels),
                "outputs": recursive,
                "producer_outputs": recursive_producers,
            },
        },
        "forbidden_outputs": ["unused/requested.unused", "excluded/bad.txt"],
        "claims": {
            "pipeline_latch_proof": False,
            "byte_bound_proof": False,
            "purpose": "functional output/demand oracle, not evaluator-lifetime proof",
        },
    }
    (root / "fixture.json").write_text(json.dumps(oracle, indent=2) + "\n", encoding="utf-8")
    return oracle


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--size", type=int, default=16)
    parser.add_argument("--no-root-build", action="store_true")
    parser.add_argument("--added-package", action="store_true")
    args = parser.parse_args()
    result = create(args.root, args.size, args.no_root_build, args.added_package)
    print(json.dumps({"root": str(args.root.absolute()), "sources": len(result["sources"]),
                      "no_root_build": result["no_root_build"]}))


if __name__ == "__main__":
    main()

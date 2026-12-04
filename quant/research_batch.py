"""Run the fixed BTC 4H factor comparison against one or more public snapshots."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
from tempfile import NamedTemporaryFile

from candidate_baseline import compare
from research_factors import BreakoutFilteredDoubleMa


EXPERIMENT = {
    "id": "btc-4h-double-ma-breakout-v1",
    "method": "retrospective-matched-comparison",
    "entryFilterBars": BreakoutFilteredDoubleMa.breakout_window,
    "sources": {
        "abu": "https://github.com/bbfamily/abu/blob/8a48f0c583737f2ce54f1130bb68616b1699b29c/abupy/FactorBuyBu/ABuFactorBuyBreak.py",
        "qbot": "https://github.com/UFund-Me/Qbot/tree/f0425ae4ae8bd02b79656b8f7039f4cd6874095e",
        "vnpy": "https://github.com/vnpy/vnpy_ctastrategy/tree/7a8768de9784dda35a7b261a7ade1dbfbff50919",
    },
}
CASES = (
    ("double-ma", "double-ma", "双均线对照组", None),
    ("breakout-filter", "double-ma", "加入突破因子的实验组", BreakoutFilteredDoubleMa),
)


def run_batch(snapshots):
    runs = []
    seen = set()
    for source in snapshots:
        digest = sha256(source).hexdigest()
        if digest in seen:
            raise ValueError("Each batch input must be a distinct snapshot")
        seen.add(digest)
        report = compare(json.loads(source), digest, CASES)
        baseline, factor = report["scenarios"]
        report["stressDeltaUsdt"] = round(factor["stressNetUsdt"] - baseline["stressNetUsdt"], 6)
        runs.append(report)
    if not runs:
        raise ValueError("A batch requires at least one snapshot")
    return {"schemaVersion": 1, "experiment": EXPERIMENT, "runs": runs}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("inputs", type=Path, nargs="+")
    args = parser.parse_args()
    if any(path.resolve() == args.output.resolve() for path in args.inputs):
        parser.error("Use a separate output path for the report")
    report = run_batch(path.read_bytes() for path in args.inputs)
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=args.output.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            json.dump(report, output, ensure_ascii=False, indent=2, allow_nan=False)
            output.write("\n")
            output.close()
            temporary.replace(args.output)
        finally:
            temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    main()

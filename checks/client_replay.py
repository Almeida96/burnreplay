"""Run against the unpacked distribution with the official MCP Python client."""

import asyncio
import csv
import json
import subprocess
import sys
import tempfile
from datetime import datetime
from pathlib import Path

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client


def exports(csv_path, root):
    with csv_path.open(encoding="utf-8") as source:
        rows = list(csv.DictReader(source))
    for key in ("requests", "errors"):
        values = [
            [int(datetime.fromisoformat(r["timestamp"]).timestamp()) + 60, r[key]]
            for r in rows
        ]
        payload = {"status": "success", "data": {
            "resultType": "matrix", "result": [{"metric": {}, "values": values}]
        }}
        (root / f"{key}.json").write_text(json.dumps(payload), encoding="utf-8")


async def verify(command, path, report):
    params = StdioServerParameters(command=command[0], args=[*command[1:], "mcp", "--report", str(path)])
    async with stdio_client(params) as streams, ClientSession(*streams) as client:
        assert (await client.initialize()).serverInfo.name == "burnreplay"
        await client.send_ping()
        tools = (await client.list_tools()).tools
        assert {tool.name for tool in tools} == {
            "replay_summary", "list_alerts", "explain_alert", "list_incidents", "inspect_incident"
        }
        assert all(tool.annotations.readOnlyHint for tool in tools)

        async def call(name, **args):
            result = await client.call_tool(name, args)
            assert not result.isError, result.content
            assert json.loads(result.content[0].text) == result.structuredContent
            return result.structuredContent

        summary = await call("replay_summary")
        assert summary["comparison"] == report["comparison"]
        lost = await call("list_incidents", change="LOST")
        assert lost["total"] == 1 and lost["incidents"][0]["id"] == "issuer-declines"
        for row in report["incidents"]:
            assert await call("inspect_incident", id=row["id"]) == row
        for side in ("baseline", "candidate"):
            assert summary[side]["summary"] == report[side]["summary"]
            for i, expected in enumerate(report[side]["alerts"]):
                page = await call("list_alerts", policy=side, limit=1, offset=i)
                assert page["alerts"][0]["index"] == i + 1
                evidence = await call("explain_alert", policy=side, index=i + 1)
                assert evidence["alert"] == expected
        rejected = await client.call_tool("replay_summary", {"path": "different.json"})
        assert rejected.isError


def main(package, root):
    jar = package / "lib" / "burnreplay-0.1.0.jar"
    command = ["java", "-jar", str(jar)]
    samples = package / "examples"
    source = samples / "minutes.csv"
    exports(source, root)

    def replay(target, policy, expected, *inputs):
        result = subprocess.run(
            [*command, "replay", "--config", samples / policy, "--out", root / target,
             "--gate", "1", *inputs], check=False
        )
        assert result.returncode == expected, result.returncode
        return json.loads((root / target / "report.json").read_text(encoding="utf-8"))

    first = replay("first", "policy.json", 2, "--csv", source)
    assert first["comparison"]["lost"] == 1 and first["comparison"]["slower"] == 2
    paired = replay("prom", "policy.json", 2,
                    "--requests", root / "requests.json", "--errors", root / "errors.json")
    assert paired == first
    revised = replay("revised", "revised.json", 0, "--csv", source)
    assert revised["comparison"]["alertDelta"] == -2 and revised["comparison"]["lost"] == 0
    asyncio.run(verify(command, root / "first" / "report.json", first))
    print("CSV and Prometheus evidence agree. Both CI outcomes and all five MCP tools verified.")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as folder:
        main(Path(sys.argv[1]).resolve(), Path(folder))

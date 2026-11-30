"""Import generated events and reconcile a paged portrait refresh against known counts."""

import argparse
from datetime import datetime, timezone
from secrets import token_hex
import time
from urllib.parse import urlsplit

from sync_mall import request


def verify(base, rows):
    endpoint = urlsplit(base)
    if endpoint.scheme != "http" or endpoint.hostname != "127.0.0.1":
        raise ValueError("Use an isolated instance on 127.0.0.1.")
    base += "/api/portrait"
    member = "volume-" + token_hex(6)
    occurred = datetime.now(timezone.utc).isoformat()
    identity = {"source": "volume-test", "externalId": member, "memberId": member}
    started = time.monotonic()
    for start in range(0, rows, 1000):
        events = [dict(source="volume-test", eventId=f"{member}-{i}", externalId=member,
                       type="PAY" if i % 10 == 0 else "VIEW", product="生成样例",
                       category=f"样例品类 {i % 20}", occurredAt=occurred)
                  for i in range(start, min(start + 1000, rows))]
        result = request(base + "/import", {"members": [identity], "events": events})
        assert result == {"inserted": len(events), "duplicates": 0}, result
    print(f"Imported {rows} events in {time.monotonic() - started:.2f}s.", flush=True)
    started = time.monotonic()
    task = request(base + "/jobs", {"memberId": member})
    assert task["status"] in {"PENDING", "RUNNING"}, task
    saw_partial = False
    while time.monotonic() - started < 300:
        task = request(base + "/jobs/" + str(task["id"]))
        if task["status"] == "FAILED":
            raise AssertionError(task)
        if task["status"] == "SUCCEEDED":
            break
        saw_partial |= 0 < task["progress"] < 100
        time.sleep(0.1)
    else:
        raise TimeoutError(task["id"])
    snapshot = request(base + "/members/" + member)
    payments = (rows + 9) // 10
    assert saw_partial
    assert (snapshot["views"], snapshot["payments"]) == (rows - payments, payments), snapshot
    assert sum(category["views"] + category["payments"] for category in snapshot["categories"]) == rows
    assert len(snapshot["evidence"]) == 100
    print(f"Job {task['id']} finished in {time.monotonic() - started:.2f}s: {rows-payments} views, "
          f"{payments} payments, intermediate progress verified, 100 most recent evidence rows.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8093")
    parser.add_argument("--rows", type=int, default=30_000)
    args = parser.parse_args()
    if args.rows < 5000:
        parser.error("Use at least 5000 events to observe intermediate progress.")
    verify(args.url.rstrip("/"), args.rows)

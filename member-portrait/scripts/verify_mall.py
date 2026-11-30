"""Verify sync against a dedicated local mall-portal and its disposable MySQL schema."""

import argparse
import json
import os
import secrets
import subprocess
import time
from urllib.parse import urlencode, urlsplit

from sync_mall import request, sync


def verify(args):
    for endpoint in (args.portal, args.portrait):
        url = urlsplit(endpoint)
        if url.scheme != "http" or url.hostname != "127.0.0.1":
            raise ValueError("This test writes fixtures and only accepts 127.0.0.1 endpoints.")
    if args.mysql_port == 3306 or not args.disposable_db:
        raise ValueError("Explicitly select a disposable, non-default MySQL port and pass --disposable-db.")

    def product_sql(body):
        command = ["mysql", "--no-defaults", "--host=127.0.0.1", f"--port={args.mysql_port}",
                   f"--user={args.mysql_user}", "--database=mall",
                   "--default-character-set=utf8mb4", "--batch", "--skip-column-names"]
        # Credentials, if needed, belong in the local environment (MYSQL_PWD).
        return subprocess.run(command, input=body.encode(), stdout=subprocess.PIPE, check=True).stdout.decode().splitlines()

    def portal(path, params=None, *, post=False):
        query = "?" + urlencode(params) if params else ""
        result = request(args.portal + "/sso" + path + query, {} if post else None)
        if result["code"] != 200:
            raise RuntimeError(f"mall {path} returned {result['code']}")
        return result.get("data")

    telephone = "199" + f"{secrets.randbelow(100_000_000):08d}"
    username = "portrait-check-" + secrets.token_hex(5)
    password = secrets.token_urlsafe(18)
    code = portal("/getAuthCode", {"telephone": telephone})
    portal("/register", {"username": username, "telephone": telephone, "password": password, "authCode": code}, post=True)
    token = portal("/login", {"username": username, "password": password}, post=True)["token"]
    member = int(request(args.portal + "/sso/info", token=token)["data"]["id"])
    products = product_sql("SELECT id FROM pms_product WHERE delete_status=0 ORDER BY id LIMIT 3;")
    assert len(products) == 3
    for product in products:
        created = request(args.portal + "/member/readHistory/create", {"productId": int(product)}, token)
        assert created["code"] == 200, created

    observed = sync(args.portal, args.portrait, token)
    assert (observed["inserted"], observed["duplicates"]) == (3, 0), observed

    # Seed an already-paid order and an unpaid order. This exercise never calls a payment gateway.
    product_sql(f"""
        INSERT INTO oms_order
            (member_id, order_sn, create_time, member_username, pay_type, status,
             payment_time, receiver_name, receiver_phone)
        VALUES ({member}, 'portrait-{member}-paid', NOW(), '{username}', 1, 1, NOW(), 'Fixture', '000'),
               ({member}, 'portrait-{member}-pending', NOW(), '{username}', 0, 0, NULL, 'Fixture', '000');
        INSERT INTO oms_order_item(order_id, order_sn, product_id, product_name, product_category_id)
        SELECT o.id,o.order_sn,p.id,p.name,p.product_category_id
        FROM oms_order o JOIN pms_product p ON p.id IN ({int(products[0])},{int(products[1])})
        WHERE o.order_sn='portrait-{member}-paid';
    """)
    imported = sync(args.portal, args.portrait, token)
    assert (imported["inserted"], imported["duplicates"]) == (1, 3), imported
    replayed = sync(args.portal, args.portrait, token)
    assert (replayed["inserted"], replayed["duplicates"]) == (0, 4), replayed
    base = args.portrait + "/api/portrait"
    job = request(base + "/jobs", {"memberId": imported["memberId"]})
    for _ in range(60):
        status = request(base + "/jobs/" + str(job["id"]))
        if status["status"] == "FAILED":
            raise RuntimeError(status)
        if status["status"] == "SUCCEEDED":
            break
        time.sleep(0.25)
    else:
        raise TimeoutError(job["id"])
    snapshot = request(base + "/members/" + imported["memberId"])
    assert (snapshot["views"], snapshot["payments"], len(snapshot["evidence"])) == (3, 1, 4), snapshot
    payment = next(event for event in snapshot["evidence"] if event["type"] == "PAY")
    assert payment["businessKey"] == f"mall:order:portrait-{member}-paid"
    assert {event["source"] for event in snapshot["evidence"]} == {"mall-read", "mall-order"}
    print(json.dumps({"jobId": job["id"], "views": 3, "paidOrders": 1, "replayDuplicates": 4,
                      "zeroOrderMemberSync": True}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--portal", default="http://127.0.0.1:8085")
    parser.add_argument("--portrait", default="http://127.0.0.1:8093")
    parser.add_argument("--mysql-port", required=True, type=int)
    parser.add_argument("--mysql-user", default=os.environ.get("MALL_TEST_MYSQL_USER", "root"))
    parser.add_argument("--disposable-db", action="store_true")
    verify(parser.parse_args())

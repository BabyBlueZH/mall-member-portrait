"""Copy one signed-in mall member's browse and paid-order pages into the local portrait service."""

import argparse
import json
import os
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    # mall credentials belong to the configured portal only.
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def request(url, body=None, token=None):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode()
    with build_opener(NoRedirect()).open(Request(url, data, headers), timeout=20) as response:
        return json.load(response)


def source_pages(base, path, params, token):
    number = 1
    while True:
        query = urlencode(dict(params, pageNum=number, pageSize=100))
        result = request(f"{base}{path}?{query}", token=token)
        if result.get("code") != 200:
            raise ValueError(f"mall rejected {path} (code={result.get('code')})")
        page = result["data"]
        rows = page.get("list")
        if rows is not None and not isinstance(rows, list):
            raise ValueError(f"mall pagination returned a non-array list for {path}")
        # Upstream may omit the list entirely for a member without orders.
        yield rows if rows is not None else []
        # mall's Mongo pageNum is zero-based in the response; both requests are one-based.
        if number >= page["totalPage"]:
            return
        number += 1


def order_fields(row):
    items = row.get("orderItemList") or []
    categories = {str(item["productCategoryId"]) for item in items if item.get("productCategoryId") is not None}
    if len(categories) == 1 and all(item.get("productCategoryId") is not None for item in items):
        category = "品类 " + next(iter(categories))
    else:
        category = "多品类订单" if len(categories) > 1 else "品类未完整记录"
    # One payment event per order, including orders with multiple line items.
    return (f"订单 {row['id']}（{len(items)} 项）", category)


def sync(portal, portrait, token):
    for url in (portal, portrait):
        endpoint = urlsplit(url)
        if endpoint.scheme != "https" and not (
            endpoint.scheme == "http" and endpoint.hostname in {"localhost", "127.0.0.1", "::1"}
        ):
            raise ValueError("Use HTTPS or a loopback HTTP endpoint.")
    info = request(portal + "/sso/info", token=token)
    if info.get("code") != 200 or not (info.get("data") or {}).get("id"):
        raise ValueError("mall login required")
    external = str(info["data"]["id"])
    member = "mall-" + external
    inserted = duplicates = 0
    for source, path, params in (
        ("mall-read", "/member/readHistory/list", {}),
        ("mall-order", "/order/list", {"status": -1}),
    ):
        identity = {"source": source, "externalId": external, "memberId": member}
        for rows in source_pages(portal, path, params, token):
            events = []
            for row in rows:
                if str(row["memberId"]) != external:
                    raise ValueError("mall page contains another member")
                if source == "mall-order":
                    if not row.get("paymentTime"):
                        continue
                    product, category = order_fields(row)
                    kind, occurred = "PAY", row["paymentTime"]
                else:
                    product = row.get("productName") or f"商品 {row['productId']}"
                    # MemberReadHistory does not store the historical category.
                    category = "浏览来源未记录品类"
                    kind, occurred = "VIEW", row["createTime"]
                event = dict(source=source, eventId=str(row["id"]), externalId=external,
                             type=kind, product=product, category=category, occurredAt=occurred)
                if kind == "PAY" and row.get("orderSn"):
                    event["businessKey"] = "mall:order:" + row["orderSn"]
                events.append(event)
            result = request(portrait + "/api/portrait/import", {"members": [identity], "events": events})
            inserted += result["inserted"]
            duplicates += result["duplicates"]
    return {"memberId": member, "inserted": inserted, "duplicates": duplicates}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--portal", default="http://127.0.0.1:8085")
    parser.add_argument("--portrait", default="http://127.0.0.1:8093")
    args = parser.parse_args()
    if not os.environ.get("MALL_MEMBER_TOKEN"):
        parser.error("set MALL_MEMBER_TOKEN to the raw mall login token")
    print(json.dumps(sync(args.portal.rstrip("/"), args.portrait.rstrip("/"),
                          os.environ["MALL_MEMBER_TOKEN"]), ensure_ascii=False))

"""Run against a local, demo-only instance with Chromium and Python Playwright."""

import argparse
import json
from pathlib import Path
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("url", help="Local application URL (use a fresh demo database)")
    parser.add_argument("--channel", default="chrome", help="Installed Chromium channel")
    parser.add_argument("--screenshot-dir", type=Path)
    args = parser.parse_args()
    if urlparse(args.url).hostname not in {"localhost", "127.0.0.1", "::1"}:
        parser.error("Use a local demo endpoint. The test imports sample events and runs jobs.")

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel=args.channel)
        page = browser.new_page(viewport={"width": 1360, "height": 900}, locale="zh-CN")
        failures = []
        page.on("pageerror", lambda error: failures.append(str(error)))
        page.goto(args.url)
        expect(page.get_by_role("heading", name="会员画像工作台")).to_be_visible()
        seed = page.get_by_role("button", name="导入双源样例")
        seed.click()
        expect(page.locator("#seed-message")).to_contain_text("会员 M001")
        seed.click()
        expect(page.locator("#seed-message")).to_contain_text("新增 0 条，跳过重复 4 条")

        analyze = page.get_by_role("button", name="分析会员")
        for attempt in range(2):
            with page.expect_response(lambda r: r.url.endswith("/jobs") and r.request.method == "POST") as queued:
                analyze.click()
            assert queued.value.ok, queued.value.status
            expect(page.locator("#job-box")).to_be_visible()
            if attempt == 0:
                job_id = queued.value.json()["id"]
                page.reload()
                expect(page.locator("#job-ref")).to_have_text(f"任务 {job_id}")
            expect(page.locator("#job-message")).to_have_text("分析完成", timeout=120000)
            expect(analyze).to_be_enabled()
        expect(page.locator("#cost")).to_contain_text("复用已有摘要")
        expect(page.locator("#views")).to_have_text("3")
        expect(page.locator("#payments")).to_have_text("1")
        expect(page.locator("#categories-count")).to_have_text("2")
        expect(page.locator("#evidence tr")).to_have_count(4)
        expect(page.locator("#evidence")).to_contain_text("demo-order")
        expect(page.locator("#evidence")).to_contain_text("demo-browse")
        expect(page.locator(".category-bar")).to_have_count(2)
        page.get_by_role("link", name="来源证据").click()
        assert page.url.endswith("#evidence-section")
        page.get_by_text("来源回执", exact=True).click()
        expect(page.locator(".event-receipts li")).to_have_text("demo-order / P1 · 计入画像")
        page.get_by_text("来源回执", exact=True).click()
        if args.screenshot_dir:
            args.screenshot_dir.mkdir(parents=True, exist_ok=True)
            page.screenshot(path=args.screenshot_dir / "portrait-desktop.png", full_page=True)

        page.set_viewport_size({"width": 390, "height": 844})
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
        assert page.locator(".table-wrap").evaluate("(area) => area.scrollWidth <= area.clientWidth")
        expect(page.locator("#summary")).to_be_visible()
        if args.screenshot_dir:
            page.screenshot(path=args.screenshot_dir / "portrait-mobile.png", full_page=True)
        page.set_viewport_size({"width": 320, "height": 780})
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
        page.set_viewport_size({"width": 390, "height": 844})
        page.get_by_label("会员编号", exact=True).fill("NO-SUCH-SMOKE-MEMBER")
        page.get_by_role("button", name="查看已有画像").click()
        expect(page.locator("#empty")).to_contain_text("尚无画像快照")
        expect(page.locator("#result")).to_be_hidden()
        page.reload()
        expect(page.locator("#evidence tr")).to_have_count(4)
        page.get_by_text("导入自己的数据", exact=True).click()
        page.locator("#batch").set_input_files({"name": "invalid.json", "mimeType": "application/json", "buffer": b"{"})
        page.get_by_role("button", name="导入文件").click()
        expect(page.locator("#seed-message")).to_contain_text("有效的 JSON")
        batch = {"members": [{"source": "ui-smoke", "externalId": "A", "memberId": "SMOKE-UI"}], "events": []}
        page.locator("#batch").set_input_files({
            "name": "custom.json", "mimeType": "application/json", "buffer": json.dumps(batch).encode(),
        })
        page.get_by_role("button", name="导入文件").click()
        expect(page.locator("#seed-message")).to_contain_text("已导入 custom.json")
        expect(page.locator('option[value="SMOKE-UI"]')).to_have_count(1)
        page.get_by_text("批量分析会员", exact=True).click()
        page.locator("#batch-members").fill("M001，SMOKE-UI")
        with page.expect_response(lambda r: r.url.endswith("/jobs/batch") and r.request.method == "POST") as batch_job:
            page.get_by_role("button", name="提交批量分析").click()
        expect(page.locator("#batch-jobs li")).to_have_count(2)
        batch_ids = [job["id"] for job in batch_job.value.json()]
        page.reload()
        expect(page.locator("#job-message")).to_contain_text("2/2 项成功", timeout=120000)
        expect(page.locator("#batch-jobs li")).to_have_count(2)
        for job_id in batch_ids:
            assert any(f"任务 {job_id} ·" in text for text in page.locator("#batch-jobs li").all_text_contents())
        page.get_by_label("会员编号", exact=True).fill("SMOKE-UI")
        page.get_by_role("button", name="查看已有画像").click()
        expect(page.locator("#evidence .no-rows")).to_contain_text("近 30 天没有来源记录")
        assert not failures, failures
        print("PASS: duplicate import, two analysis jobs, cached summary, 3 views / 1 payment, "
              "two sources, receipts, mobile layout, persisted snapshot, custom JSON import and resume after page reload")
        browser.close()


if __name__ == "__main__":
    main()

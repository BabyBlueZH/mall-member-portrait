'use strict';

const byId = id => document.getElementById(id);
const api = '/api/portrait';
const number = new Intl.NumberFormat('zh-CN');
const dateTime = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium' });
const jobStates = {
  PENDING: '等待执行', RUNNING: '正在分析', SUCCEEDED: '分析完成', FAILED: '分析失败', MISSING: '任务已不存在',
};
const trackingKey = 'portrait.active-jobs';

async function request(path, options) {
  const response = await fetch(api + path, { ...options, cache: 'no-store' });
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}));
    const error = new Error(detail.detail || detail.message || ('请求失败，HTTP ' + response.status));
    error.status = response.status;
    throw error;
  }
  return response.json();
}

function message(id, value, error = false) {
  const box = byId(id);
  box.textContent = value;
  box.classList.toggle('error', error);
}

function setBusy(busy) {
  for (const element of document.querySelectorAll(
    '#query input, #query button, #file-form input, #file-form button, #batch-query input, #batch-query button, #seed, #resume'
  )) {
    element.disabled = busy;
  }
}

function formatDate(value) {
  if (!value) return '—';
  const date = new Date(value);
  return Number.isNaN(date.valueOf()) ? String(value) : dateTime.format(date);
}

function appendCell(row, value, detail) {
  const cell = row.insertCell();
  cell.textContent = value == null ? '—' : String(value);
  if (detail != null) {
    const description = document.createElement('small');
    description.textContent = detail;
    cell.appendChild(description);
  }
  return cell;
}

function showNoRows(table, columns, label) {
  const cell = appendCell(table.insertRow(), label);
  cell.colSpan = columns;
  cell.className = 'no-rows';
}

function appendReceipts(cell, memberId, event) {
  if (!event.businessKey) return;
  const details = document.createElement('details');
  details.className = 'event-receipts';
  const toggle = document.createElement('summary');
  toggle.textContent = '来源回执';
  const list = document.createElement('ul');
  list.setAttribute('aria-live', 'polite');
  details.append(toggle, list);
  cell.appendChild(details);
  let loaded = false;
  details.addEventListener('toggle', async () => {
    if (!details.open || loaded) return;
    loaded = true;
    list.textContent = '正在读取…';
    const params = new URLSearchParams({ type: event.type, businessKey: event.businessKey });
    try {
      const receipts = await request('/members/' + encodeURIComponent(memberId) + '/receipts?' + params);
      list.replaceChildren(...receipts.map(receipt => {
        const item = document.createElement('li');
        const row = receipt.event;
        item.textContent = row.source + ' / ' + row.eventId + (receipt.counted ? ' · 计入画像' : ' · 跨源重复');
        return item;
      }));
    } catch {
      list.textContent = '读取失败，折叠后可重试。';
      loaded = false;
    }
  });
}

function showEmpty(memberId, title, hint) {
  byId('report-links').hidden = true;
  byId('profile-heading').textContent = memberId;
  byId('snapshot-date').textContent = '';
  byId('result').hidden = true;
  const empty = byId('empty');
  empty.querySelector('strong').textContent = title;
  empty.querySelector('p').textContent = hint;
  empty.hidden = false;
}

function showSnapshot(snapshot) {
  byId('report-links').hidden = false;
  byId('profile-heading').textContent = snapshot.memberId;
  byId('snapshot-date').textContent = '近 30 天 · 截至 ' + formatDate(snapshot.asOf);
  byId('views').textContent = number.format(snapshot.views);
  byId('payments').textContent = number.format(snapshot.payments);
  byId('categories-count').textContent = number.format(snapshot.categories.length);
  byId('summary').textContent = snapshot.summary;
  const modes = { LOCAL: '本地规则', MODEL: '外部模型', FALLBACK: '本地回退' };
  byId('mode').textContent = modes[snapshot.summaryMode] || snapshot.summaryMode;
  if (snapshot.summaryCached) {
    byId('cost').textContent = '复用已有摘要，本次未发起新的模型请求。';
  } else if (snapshot.summaryMode === 'LOCAL') {
    byId('cost').textContent = '由本地规则生成，本次未调用外部模型。';
  } else {
    byId('cost').textContent = '本次未命中摘要缓存。实际费用以模型服务商账单为准。';
  }
  const categories = byId('categories');
  categories.replaceChildren();
  const scale = snapshot.categories.reduce((max, item) => Math.max(max, item.views + item.payments), 1);
  for (const category of snapshot.categories) {
    const row = categories.insertRow();
    const name = appendCell(row, category.category);
    const bar = document.createElement('div');
    bar.className = 'category-bar';
    bar.setAttribute('aria-hidden', 'true');
    for (const [kind, count] of [['view', category.views], ['pay', category.payments]]) {
      const segment = document.createElement('i');
      segment.className = kind;
      segment.style.width = (100 * count / scale) + '%';
      bar.appendChild(segment);
    }
    name.appendChild(bar);
    appendCell(row, number.format(category.views)).className = 'numeric';
    appendCell(row, number.format(category.payments)).className = 'numeric';
  }
  if (!snapshot.categories.length) showNoRows(categories, 3, '近 30 天没有可统计的品类。');
  const evidence = byId('evidence');
  evidence.replaceChildren();
  for (const event of snapshot.evidence) {
    const row = evidence.insertRow();
    appendReceipts(appendCell(row, event.source, event.eventId), snapshot.memberId, event);
    const action = appendCell(row, '');
    const label = document.createElement('span');
    label.className = 'event-type ' + (event.type === 'PAY' ? 'pay' : 'view');
    label.textContent = { VIEW: '浏览', PAY: '支付' }[event.type] || event.type;
    action.appendChild(label);
    appendCell(row, event.product, event.category);
    appendCell(row, event.externalId);
    appendCell(row, formatDate(event.occurredAt));
  }
  if (!snapshot.evidence.length) showNoRows(evidence, 5, '近 30 天没有来源记录。');
  const total = snapshot.views + snapshot.payments;
  byId('evidence-count').textContent = snapshot.evidence.length < total
    ? '最近 ' + number.format(snapshot.evidence.length) + ' 条 / 共 ' + number.format(total) + ' 条'
    : number.format(snapshot.evidence.length) + ' 条记录';
  byId('empty').hidden = true;
  byId('result').hidden = false;
}

async function members() {
  const list = await request('/members');
  byId('members').replaceChildren(...list.map(id => new Option(id, id)));
}

async function loadSnapshot(memberId) {
  try {
    const snapshot = await request('/members/' + encodeURIComponent(memberId));
    showSnapshot(snapshot);
  } catch (error) {
    if (error.status === 404) {
      showEmpty(memberId, '尚无画像快照', '首次使用可导入双源样例，然后分析会员 M001。其他会员请先确认已接入行为事件。');
      return;
    }
    showEmpty(memberId, '画像读取失败', '确认服务已启动后，点击“查看已有画像”重试。');
    throw error;
  }
}

function selectedMember() {
  const input = byId('member');
  input.value = input.value.trim();
  return input.reportValidity() ? input.value : null;
}

async function viewExisting() {
  const id = selectedMember();
  if (!id) return;
  setBusy(true);
  byId('job-box').hidden = true;
  message('job-message', '');
  try {
    await loadSnapshot(id);
  } catch (error) {
    message('job-message', error.message, true);
  } finally {
    setBusy(false);
  }
}

function showJob(job) {
  byId('job-box').hidden = false;
  byId('progress').value = job.progress;
  byId('percent').textContent = job.progress + '%';
  byId('job-ref').textContent = '任务 ' + job.id;
  message('job-message', jobStates[job.status] || job.status, job.status === 'FAILED');
}

function trackedJobs() {
  try {
    const tracking = JSON.parse(sessionStorage.getItem(trackingKey));
    if (tracking && typeof tracking.batch === 'boolean' && Array.isArray(tracking.ids) &&
        tracking.ids.length > 0 && tracking.ids.length <= 8 && tracking.ids.every(Number.isSafeInteger)) {
      return tracking;
    }
  } catch {
    // A blocked or cleared browser session does not affect server-side task persistence.
  }
  return null;
}

function rememberJobs(tracking) {
  try {
    if (tracking) sessionStorage.setItem(trackingKey, JSON.stringify(tracking));
    else sessionStorage.removeItem(trackingKey);
  } catch {
    // Polling still works in the current document when storage is disabled.
  }
}

function getJob(id) {
  return request('/jobs/' + encodeURIComponent(id)).catch(error => {
    if (error.status === 404) return { id, status: 'MISSING', progress: 0 };
    throw error;
  });
}

async function followJobs(tracking, jobs) {
  const { batch, ids } = tracking;
  const active = job => job.status === 'PENDING' || job.status === 'RUNNING';
  const show = batch ? showBatchJobs : current => showJob(current[0]);
  byId('resume').hidden = true;
  byId('batch-jobs').hidden = !batch;
  byId('job-box').hidden = batch;
  if (batch) byId('batch-query').closest('details').open = true;
  try {
    jobs ??= await Promise.all(ids.map(getJob));
    const deadline = Date.now() + 120000;
    while (jobs.some(active)) {
      show(jobs);
      if (Date.now() >= deadline) throw new Error('任务仍在后台运行。');
      await new Promise(resolve => setTimeout(resolve, 450));
      jobs = await Promise.all(jobs.map(job => active(job) ? getJob(job.id) : job));
    }
  } catch (error) {
    message('job-message', error.message, true);
    byId('resume').hidden = false;
    return;
  }

  rememberJobs(null);
  show(jobs);
  const completed = jobs.filter(job => job.status === 'SUCCEEDED');
  if (batch) {
    message('job-message', '批量分析完成：' + completed.length + '/' + jobs.length + ' 项成功。',
      completed.length < jobs.length);
  } else if (!completed.length) {
    message('job-message', jobs[0].error || '任务已不存在，请重新提交。', true);
  }
  if (completed.length) {
    byId('member').value = completed[0].memberId;
    await loadSnapshot(completed[0].memberId);
  }
}

async function resumeTracking() {
  const tracking = trackedJobs();
  if (!tracking) {
    byId('resume').hidden = true;
    return viewExisting();
  }
  setBusy(true);
  try {
    await followJobs(tracking);
  } catch (error) {
    message('job-message', error.message, true);
  } finally {
    setBusy(false);
  }
}

byId('seed').addEventListener('click', async () => {
  setBusy(true);
  message('seed-message', '正在导入…');
  try {
    const result = await request('/demo', { method: 'POST' });
    byId('member').value = result.memberId;
    message('seed-message', '会员 ' + result.memberId + '，新增 ' + result.inserted + ' 条，跳过重复 ' + result.duplicates + ' 条。');
    byId('job-box').hidden = true;
    message('job-message', '');
    await Promise.all([members(), loadSnapshot(result.memberId)]);
  } catch (error) {
    message('job-message', error.message, true);
    if (byId('seed-message').textContent === '正在导入…') message('seed-message', '导入失败，可重试。', true);
  } finally {
    setBusy(false);
  }
});

byId('load').addEventListener('click', viewExisting);
byId('resume').addEventListener('click', resumeTracking);
byId('file-form').addEventListener('submit', async event => {
  event.preventDefault();
  const file = byId('batch').files[0];
  if (!file) return;
  setBusy(true);
  try {
    const batch = JSON.parse(await file.text());
    const result = await request('/import', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(batch),
    });
    message('seed-message', '已导入 ' + file.name + '，新增 ' + result.inserted + ' 条，跳过重复 ' + result.duplicates + ' 条。');
    await members();
  } catch (error) {
    message('seed-message', error instanceof SyntaxError ? '文件不是有效的 JSON，请检查后重新选择。' : error.message, true);
  } finally {
    setBusy(false);
  }
});

byId('query').addEventListener('submit', async event => {
  event.preventDefault();
  const memberId = selectedMember();
  if (!memberId) return;
  byId('job-box').hidden = true;
  message('job-message', '正在提交任务…');
  setBusy(true);
  try {
    const job = await request('/jobs', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ memberId }),
    });
    const tracking = { batch: false, ids: [job.id] };
    rememberJobs(tracking);
    await followJobs(tracking, [job]);
  } catch (error) {
    message('job-message', error.message, true);
  } finally {
    setBusy(false);
  }
});

function showBatchJobs(jobs) {
  const list = byId('batch-jobs');
  list.hidden = false;
  list.replaceChildren(...jobs.map(job => {
    const item = document.createElement('li');
    item.textContent = (job.memberId ? job.memberId + ' · ' : '') + '任务 ' + job.id + ' · ' +
      (jobStates[job.status] || job.status) + ' · ' + job.progress + '%';
    return item;
  }));
}

byId('batch-query').addEventListener('submit', async event => {
  event.preventDefault();
  const memberIds = [...new Set(byId('batch-members').value.split(/[,，\s]+/).filter(Boolean))];
  if (!memberIds.length || memberIds.length > 8) {
    message('job-message', '请填写 1 到 8 个不同的会员编号。', true);
    return;
  }
  setBusy(true);
  byId('job-box').hidden = true;
  message('job-message', '正在提交批量任务…');
  try {
    const jobs = await request('/jobs/batch', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ memberIds }),
    });
    const tracking = { batch: true, ids: jobs.map(job => job.id) };
    rememberJobs(tracking);
    await followJobs(tracking, jobs);
  } catch (error) {
    message('job-message', error.message, true);
  } finally {
    setBusy(false);
  }
});

members().catch(error => message('seed-message', '未能读取会员列表。' + error.message, true));
resumeTracking();

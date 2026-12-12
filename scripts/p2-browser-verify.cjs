// 使用项目或 NODE_PATH 中的 Playwright，可通过 CHROME_PATH 指定本机浏览器。
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const repo = path.resolve(__dirname, '..');
const statePath = path.join(repo, '.local-repro', 'server.json');
const output = path.join(repo, '.local-repro', 'p2-browser');
const beforePath = path.join(output, 'before-restart.json');
fs.mkdirSync(output, { recursive: true });
const stage = process.argv[2];
assert.ok(['before', 'after'].includes(stage), '请指定 before 或 after 阶段');
const state = JSON.parse(fs.readFileSync(statePath, 'utf8'));
const baseUrl = state.baseUrl;
assert.match(baseUrl, /^http:\/\/127\.0\.0\.1:\d+$/, '只允许本地复现服务');
const password = process.env.ALIGO_DEMO_PASSWORD || fs.readFileSync(state.stdout, 'utf8').match(/账号：demo-user，密码：([A-Za-z0-9_-]+)/)?.[1];
assert.ok(password, '缺少本地演示登录信息');

async function login(page) {
  await page.goto(baseUrl + '/login');
  await page.fill('#username', 'demo-user');
  await page.fill('#password', password);
  await Promise.all([page.waitForURL(baseUrl + '/'), page.click('button[type="submit"]')]);
  await page.goto(baseUrl + '/chat.html');
  await page.waitForFunction(() => document.querySelector('#input') && document.querySelector('#sendBtn'));
  await page.waitForFunction(() => !document.querySelector('#input').disabled && !document.querySelector('#sendBtn').disabled, null, { timeout: 20000 });
}

async function memory(page, sessionId) {
  const response = await page.request.get(baseUrl + '/api/debug/memory/' + encodeURIComponent(sessionId) + '?tenantId=tenant-alibaba');
  assert.equal(response.status(), 200);
  return response.json();
}

async function send(page, query) {
  await page.fill('#input', query);
  const responsePromise = page.waitForResponse(response => response.url().includes('/api/chat/stream'), { timeout: 60000 });
  await page.click('#sendBtn');
  const response = await responsePromise;
  assert.equal(response.status(), 200);
  const itinerary = page.locator('#chat .card').filter({ hasText: '行程卡片' }).last();
  await itinerary.waitFor({ state: 'visible', timeout: 20000 });
  await page.waitForFunction(() => !document.querySelector('#sendBtn').disabled, null, { timeout: 20000 });
}

async function verify() {
  const browser = await chromium.launch({
    headless: true,
    executablePath: process.env.CHROME_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe',
    args: ['--disable-background-networking']
  });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
  page.setDefaultTimeout(20000);
  page.setDefaultNavigationTimeout(30000);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  try {
    await login(page);
    if (stage === 'after') {
      const before = JSON.parse(fs.readFileSync(beforePath, 'utf8'));
      assert.notEqual(state.startedUtc, before.startedUtc, '服务尚未重启');
      await page.evaluate(sessionId => localStorage.setItem('aligo_session:tenant-alibaba', sessionId), before.sessionId);
      await page.reload();
      await page.waitForFunction(() => document.querySelector('#input') && document.querySelector('#sendBtn'));
    }
    if (stage === 'before') {
      await page.evaluate(() => localStorage.removeItem('aligo_session:tenant-alibaba'));
      await page.reload();
      await send(page, '为我规划行程：2027/1/3杭州到上海出差，预算5000元');
      const sessionId = await page.evaluate(() => localStorage.getItem('aligo_session:tenant-alibaba'));
      assert.ok(sessionId, '浏览器未保存会话编号');
      const snapshot = await memory(page, sessionId);
      const draft = typeof snapshot.itineraryDraft === 'string' ? JSON.parse(snapshot.itineraryDraft) : snapshot.itineraryDraft;
      assert.equal(draft.departure, '杭州');
      assert.equal(draft.destination, '上海');
      assert.equal(draft.date, '2027-01-03');
      assert.ok(draft.flightQuote.quotedAt);
      assert.equal(snapshot.messages.length, 2);
      assert.equal(snapshot.turns.length, 1);
      fs.writeFileSync(beforePath, JSON.stringify({ sessionId, startedUtc: state.startedUtc, messages: snapshot.messages.length, turns: snapshot.turns.length, draft }, null, 2));
      await page.screenshot({ path: path.join(output, 'before-restart.png'), fullPage: true });
      console.log('PASS 浏览器首轮规划与快照');
      return;
    }

    const before = JSON.parse(fs.readFileSync(beforePath, 'utf8'));
    console.log('恢复会话', before.sessionId);
    const restored = await memory(page, before.sessionId);
    console.log('已读取恢复快照', restored.messages.length, restored.turns.length);
    assert.equal(restored.messages.length, before.messages);
    assert.equal(restored.turns.length, before.turns);
    const restoredDraft = typeof restored.itineraryDraft === 'string' ? JSON.parse(restored.itineraryDraft) : restored.itineraryDraft;
    assert.equal(restoredDraft.flightQuote.quotedAt, before.draft.flightQuote.quotedAt);
    const historyCard = page.locator('#chat .card').filter({ hasText: '历史报价 · 待复核' });
    await historyCard.waitFor({ state: 'visible', timeout: 15000 });
    assert.match(await historyCard.innerText(), /杭州.*上海/);
    assert.match(await historyCard.innerText(), /2027-01-03/);
    assert.ok((await historyCard.innerText()).includes(restoredDraft.flightQuote.quotedAt));
    assert.equal(await historyCard.locator('button.order').count(), 0, '历史报价不得显示下单按钮');
    assert.match(await page.locator('#chat').innerText(), /为我规划行程：2027\/1\/3杭州到上海出差，预算5000元/);
    await page.screenshot({ path: path.join(output, 'restored-history.png'), fullPage: true });

    await send(page, '帮我规划，预算改为1500元');
    const after = await memory(page, before.sessionId);
    const afterDraft = typeof after.itineraryDraft === 'string' ? JSON.parse(after.itineraryDraft) : after.itineraryDraft;
    assert.equal(afterDraft.budget, 1500);
    assert.equal(afterDraft.departure, '杭州');
    assert.equal(afterDraft.destination, '上海');
    assert.equal(afterDraft.date, '2027-01-03');
    assert.notEqual(afterDraft.flightQuote.quotedAt, before.draft.flightQuote.quotedAt);
    const latestItinerary = page.locator('#chat .card').filter({ hasText: '行程卡片' }).last();
    assert.match(await latestItinerary.innerText(), /杭州.*上海/);
    assert.match(await latestItinerary.innerText(), /2027-01-03/);
    assert.equal(await latestItinerary.locator('button.order').count(), 1);
    assert.deepEqual(errors, []);
    await page.screenshot({ path: path.join(output, 'resumed-budget-1500.png'), fullPage: true });
    await page.reload();
    await historyCard.waitFor({ state: 'visible' });
    assert.equal(await page.locator('#chat .msg.user').count(), 2);
    assert.equal(await page.locator('#chat .msg.assistant').count(), 2);
    assert.equal(await page.locator('#chat button.order').count(), 0);
    assert.ok((await historyCard.innerText()).includes(afterDraft.flightQuote.quotedAt));
    fs.writeFileSync(path.join(output, 'browser-verification.json'), JSON.stringify({
      status: 'PASS',
      checkedUtc: new Date().toISOString(),
      sessionId: before.sessionId,
      restoredMessages: restored.messages.length,
      historicalQuote: restoredDraft.flightQuote.quotedAt,
      resumedBudget: 1500,
      newQuote: afterDraft.flightQuote.quotedAt,
      historicalOrderButtonCount: 0,
      turnsAfterReload: after.turns.length
    }, null, 2));
    console.log('PASS 浏览器重启续聊：历史消息、草稿、报价恢复，1500元续聊刷新报价');
    console.log('报告：' + path.join(output, 'browser-verification.json'));
  } catch (error) {
    console.error('页面错误', errors);
    console.error('聊天内容', await page.locator('#chat').innerText().catch(() => ''));
    await page.screenshot({ path: path.join(output, 'failure.png'), fullPage: true }).catch(() => {});
    throw error;
  } finally {
    await browser.close();
  }
}

verify().catch(error => {
  console.error(error);
  process.exitCode = 1;
});

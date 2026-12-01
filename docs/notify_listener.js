(function() {
if (window.__museNotifyInstalled) return 'installed';
var bridge = window.MuseFloatNotify;
if (!bridge || typeof bridge.onMonitorMessage!== 'function') return 'no-bridge';
window.__museNotifyInstalled = true;

var MARKER = '【监控提醒】';
var PROBE = '【Float探活】';
var probeAcked = [];
// 已见过的带标记消息哈希：基线（注入时页面上已有的）+ 本会话已上报的，
// 都记在这里，只对之后新出现的上报（自查 🔴3：切对话/历史加载不误弹）
// 记录在案（冷读 🟢7）：seen 无界增长，只记带标记消息的哈希、量级小；
// 原生侧还有一层持久化去重兜底，本轮不改。
var seen = {};
var baselineDone = false;
// 基线窗口（冷读 🔴1①）：注入后 5 秒内只记录不上报，慢渲染迟到的历史消息不误弹
var baselineUntil = Date.now() + 5000;
var lastPath = location.pathname;
var scanTimer = null;
var baselineTimer = null;
var recheckTimer = null;
// 已见块里文档顺序最靠后的一个元素（懒加载方向判定用，冷读 🔴1③）
var lastSeenEl = null;
// 流式稳定性待复查表：元素 -> 上次见到的文本长度（冷读 🟡3）
var pendingLens = [];
// 文本级稳定性：哈希 -> 长度（页面重渲染换元素时不重置，2026-12-01）
var pendingTexts = {};
// 桥拒绝重试计数：哈希 -> 次数（超 5 次放弃，防无限复查）
var retryCounts = {};
// 上次扫描结果（探活诊断带出，定位卡在哪一步）
var lastScanInfo = '无';
// 防抖最长等待起点（活跃对话里防抖被一直重置会饿死判定）
var firstMutAt = 0;

function hashOf(s) {
var h = 5381;
for (var i = 0; i < s.length; i++) { h = ((h << 5) + h + s.charCodeAt(i)) | 0;}
return 'h' + h + '_' + s.length;
}

// 找“最深的、以标记开头的元素”：消息正文容器。
// 不绑死某个选择器（页面结构真机才知道），用文本特征找，页面改版只伤一层。
// 现状说明（冷读 🟡2，本轮未收紧）：现判定认“任意段落开头”，不认“消息开头”，
// 普通回复中间某段以标记开头（如讨论本功能时贴示例）也会命中。
// 收紧到消息级要先在真机上拿到消息容器的结构特征定锚，待真机 DOM 后再改，
// 不要当成已修。
// 性能（冷读 🟡5）：只扫传入的 roots 子树（MutationObserver 的 addedNodes），
// 不再全量 querySelectorAll('*')；预筛用 textContent（不触发布局），
// 命中候选才读 innerText。
function findMarkerBlocks(roots, marker) {
var out = [];
function consider(el) {
var tag = el.tagName;
if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'TEXTAREA' || tag === 'INPUT') return;
// 输入区里的文字不算消息（用户自己打的标记不弹）；
// 裸 contenteditable（空值）也可编辑，选择器不带 ="true"（冷读 🟡1 部分，
// 与 v1.5.1 冷读 🟢2 同一教训）。
// 2026-12-01 放宽：去掉 form——消息列表若在 form 里会被整片挡掉，
// 输入区靠 textarea/[contenteditable] 已够
if (el.closest && el.closest('textarea, [contenteditable]')) return;
// 能识别出是用户消息的跳过。现状（冷读 🟡1 部分）：data-role/data-author
// 是猜测属性，muse.ai 真实 DOM 未验证过，识别不出时靠标记约定
// （只有助手发标记）；真实判别特征待真机 DOM 定锚，本轮不动。
if (el.closest && el.closest('[data-role="user"], [data-author="user"]')) return;
// 预筛（2026-12-01 放宽）：textContent 含标记才读 innerText——原要求
// textContent 以标记开头，气泡里若有隐藏标签/头像文字在前会被误杀；
// 含标记 + innerText 以标记开头（innerText 不含隐藏元素）双条件
if ((el.textContent || '').indexOf(marker) < 0) return;
var t = (el.innerText || '').trim();
if (t.indexOf(marker)!== 0) return;
// 只留最深的（2026-12-01 改）：子元素带全文时父元素才不算——原文被
// 拆成多个 span 时没有任何子元素带全文，父元素保留（原规则只要子元素
// 以标记开头就跳过父元素，拆段时只剩标记段、被长度门槛挡掉，永不报）
var deeper = false;
var kids = el.querySelectorAll('*');
for (var j = 0; j < kids.length; j++) {
if ((kids[j].innerText || '').trim() === t) { deeper = true; break;}
}
if (!deeper) out.push({ el: el, text: t});
}
for (var r = 0; r < roots.length; r++) {
var root = roots[r];
if (!root || root.nodeType!== 1) continue;
consider(root);
var all = root.querySelectorAll('*');
for (var i = 0; i < all.length; i++) consider(all[i]);
}
// 包含过滤（冷读 🟡1）：祖先块与后代块同时入选时丢祖先，防同一条提醒
// 重复上报、短对话触发 >3 批量守卫整批吞掉；后代文本不够长（拆 span
// 时只有标记段、过不了长度门槛）时保留祖先，拆段修复不受影响
out = out.filter(function(b) {
for (var k = 0; k < out.length; k++) {
if (out[k]!== b && b.el.contains(out[k].el) && out[k].text.length > marker.length + 2) return false;
}
return true;
});
return out;
}

function markSeen(block) {
seen[hashOf(block.text)] = true;
// 维护“最靠后的已见块”：新块在它之后才更新（文档顺序比序）
if (!lastSeenEl ||!lastSeenEl.isConnected ||
(lastSeenEl.compareDocumentPosition(block.el) & Node.DOCUMENT_POSITION_FOLLOWING)) {
lastSeenEl = block.el;
}
// 从待复查表里去掉（已定性，不用再等稳定）
for (var i = pendingLens.length - 1; i >= 0; i--) {
if (pendingLens[i].el === block.el) pendingLens.splice(i, 1);
}
}

// 懒加载方向判定（冷读 🔴1③）：新增块位置在已有消息之前（向上插入的
// 历史消息）只记 seen 不上报；真新消息总是追加在列表末尾。
function isHistoryBlock(el) {
if (!lastSeenEl ||!lastSeenEl.isConnected || el === lastSeenEl) return false;
return (lastSeenEl.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_PRECEDING)!== 0;
}

function report(block) {
var snippet = block.text.slice(MARKER.length).replace(/\s+/g, ' ').trim().slice(0, 200);
if (!snippet) return false;
// 令牌从 window 全局动态读（冷读 🟢6，记录在案）：主 frame 内页面自身脚本
// 也能读到并伪造监控通知，属已接受风险——令牌防的是跨域 iframe，不是页面本身。
// 返回原生侧是否接受（2026-12-01 外部审查）：桥拒绝（令牌/来源/限流）时
// 不记 seen，留待复查重试，不再一报就永久吞掉
try { return bridge.onMonitorMessage(snippet, window.__museCopyToken) === true; } catch (e) { return false; }
}

function diagnose() {
var all = document.querySelectorAll('*');
var contain = 0, startInner = 0, inInput = 0, sample = '';
for (var i = 0; i < all.length; i++) {
var el = all[i];
if ((el.textContent || '').indexOf(MARKER) < 0) continue;
contain++;
if (el.closest && el.closest('textarea, [contenteditable]')) { inInput++; continue; }
var it = (el.innerText || '').trim();
if (it.indexOf(MARKER) === 0) {
startInner++;
if (!sample) {
var chain = [];
var n = el;
for (var d = 0; d < 6 && n; d++) { chain.push(n.tagName); n = n.parentElement; }
sample = chain.join('>') + '|' + it.slice(0, 40);
}
}
}
return '含标记' + contain + ' 开头' + startInner + ' 输入区' + inInput + ' 样本:' + sample + ' 上次扫描:' + lastScanInfo;
}

function scan(silent, roots) {
// 探活（§5.7）：只按元素去重（冷读 🔴1：原按文本哈希去重，相同文本的
// 探活第二次起永不应答）。基线期只把元素标记为历史、不应答（旧探活不
// 刷屏）；基线后新元素立即应答并带扫描诊断；不等流式稳定（探活文本
// 完整出现才匹配到全串）
probeAcked = probeAcked.filter(function(x) { return x.isConnected; });
var probes = findMarkerBlocks([document.body], PROBE);
for (var q = 0; q < probes.length; q++) {
var pb = probes[q];
if (probeAcked.indexOf(pb.el) >= 0) continue;
probeAcked.push(pb.el);
if (silent || !baselineDone || Date.now() < baselineUntil) continue;
try { bridge.onProbeAck(diagnose(), window.__museCopyToken); } catch (e) {}
}
if (Object.keys(pendingTexts).length > 50) pendingTexts = {};
var blocks = findMarkerBlocks(roots, MARKER);
var fresh = [];
for (var i = 0; i < blocks.length; i++) {
var b = blocks[i];
// 流式输出刚冒头时文本可能只有标记本身，等内容出来再判
if (b.text.length <= MARKER.length + 2) continue;
if (seen[hashOf(b.text)]) continue;
fresh.push(b);
}
lastScanInfo = '块' + blocks.length + ' 新' + fresh.length + ' [' + fresh.map(function(x) { return x.text.slice(0, 12); }).join('/') + ']';
// 扫描心跳（2026-12-01）：每次扫描把结果报给原生诊断栏，
// 不依赖探活往返就能从截图看出 JS 活没活、扫到什么
function reportScan() { try { bridge.onScanReport(lastScanInfo); } catch (e) {} }
if (!fresh.length) { lastScanInfo += ' 无新'; reportScan(); return; }
// 基线期（注入后 5 秒内或切对话静默重扫）：只记录不上报（冷读 🔴1①）
if (silent ||!baselineDone || Date.now() < baselineUntil) {
for (var s = 0; s < fresh.length; s++) markSeen(fresh[s]);
lastScanInfo += ' 基线记seen';
reportScan();
return;
}
// 历史块先记 seen（向上懒加载/虚拟列表重挂载的旧消息），不计入批量守卫
var cand = [];
for (var h = 0; h < fresh.length; h++) {
if (isHistoryBlock(fresh[h].el)) markSeen(fresh[h]);
else cand.push(fresh[h]);
}
// 批量守卫（冷读 🔴1②，2026-12-01 修）：候选 >3 视为批量渲染，
// 但保留最新一条继续判定——原整批吞掉，长对话里旧消息重挂载
// 会把真新消息一起吞掉（真机第五次测试疑似此因）
if (cand.length > 3) {
for (var m = 0; m < cand.length - 1; m++) markSeen(cand[m]);
cand = cand.slice(cand.length - 1);
lastScanInfo += ' 批量留最新';
}
var needRecheck = false;
for (var n = 0; n < cand.length; n++) {
var block = cand[n];
// 流式稳定性（冷读 🟡3，2026-12-01 修）：同元素长度不变，或同文本
// （哈希+长度）在两次 scan 都出现（页面重渲染换元素时不重置），
// 避开半截文本先报、全文再报一次，也防元素 churn 永不稳定。
var stable = false;
for (var p = 0; p < pendingLens.length; p++) {
if (pendingLens[p].el === block.el) {
if (pendingLens[p].len === block.text.length) stable = true;
else pendingLens[p].len = block.text.length;
break;
}
}
var th = hashOf(block.text);
if (!stable && pendingTexts[th] === block.text.length) stable = true;
if (stable) {
if (report(block)) {
markSeen(block);
delete retryCounts[th];
lastScanInfo += ' 已上报';
} else {
retryCounts[th] = (retryCounts[th] || 0) + 1;
if (retryCounts[th] > 5) { markSeen(block); lastScanInfo += ' 桥拒绝放弃'; }
else { needRecheck = true; lastScanInfo += ' 桥拒绝待重试'; }
}
} else {
if (p === pendingLens.length) pendingLens.push({ el: block.el, len: block.text.length});
pendingTexts[th] = block.text.length;
needRecheck = true;
lastScanInfo += ' 待稳定';
}
}
reportScan();
// 有待稳定的块时主动安排一次复查（文本停住后不会再有 mutation 触发 scan）
if (needRecheck) {
if (recheckTimer) clearTimeout(recheckTimer);
recheckTimer = setTimeout(function() {
if (document.body) scan(false, [document.body]);
}, 1000);
}
}

function armBaseline() {
// DOM 连续 1.5 秒无变动才建基线（gimi #3 并入 🔴1）：每次有变动就重新计时，
// 不靠固定延时猜渲染完成
if (baselineTimer) clearTimeout(baselineTimer);
baselineTimer = setTimeout(function() {
if (document.body) scan(true, [document.body]);
baselineDone = true;
}, 1500);
}

function scheduleScan(roots) {
// 单页应用切了对话：立即置 baselineDone=false 停上报，等 DOM 安静 1.5 秒
// 再静默重建基线（gimi #3 并入 🔴1），历史里的旧提醒不弹
if (location.pathname !== lastPath) {
lastPath = location.pathname;
baselineDone = false;
baselineUntil = Date.now() + 5000;
armBaseline();
return;
}
// 基线未建完期间：只续基线计时，不做普通判定
if (!baselineDone) { armBaseline(); return; }
// 防抖：文本连续 3 秒无变化才判定，避开流式输出半截文本（冷读 🟡3，
// 原 1.5 秒拉长到 3 秒）
if (scanTimer) clearTimeout(scanTimer);
// 防抖最长等待 10 秒（2026-12-01 修）：活跃对话里 mutation 不断会把
// 3 秒防抖一直重置、判定饿死；从第一次变动起最多等 10 秒强制判定
if (!firstMutAt) firstMutAt = Date.now();
var wait = Math.min(3000, Math.max(0, 10000 - (Date.now() - firstMutAt)));
scanTimer = setTimeout(function() { firstMutAt = 0; if (document.body) scan(false, [document.body]); }, wait);
}

var observer = new MutationObserver(function(mutations) {
// 只收集变化涉及的子树根（addedNodes + characterData 的父元素），
// 不再每次全量扫（冷读 🟡5）
var roots = [];
for (var i = 0; i < mutations.length; i++) {
var mut = mutations[i];
if (mut.type === 'characterData') {
if (mut.target.parentElement) roots.push(mut.target.parentElement);
} else {
for (var j = 0; j < mut.addedNodes.length; j++) {
var an = mut.addedNodes[j];
// 文本节点也要触发扫描（2026-12-01 外部审查）：页面用文本节点插入/
// 替换文字时只认元素节点会漏扫，文本节点取父元素
if (an.nodeType === 1) roots.push(an);
else if (an.nodeType === 3 && an.parentElement) roots.push(an.parentElement);
}
// 节点删除/替换也可能改变消息文本，父容器一并触发
if (mut.removedNodes.length && mut.target.nodeType === 1) roots.push(mut.target);
}
}
if (roots.length) scheduleScan(roots);
});
if (document.body) {
observer.observe(document.body, { childList: true, subtree: true, characterData: true});
}
// 注入后先等页面把历史消息渲染完，再建基线（基线之前的不弹）；
// 基线窗口 5 秒（冷读 🔴1①），慢渲染迟到的旧消息也只记录不上报
setTimeout(function() { if (document.body) scan(true, [document.body]); baselineDone = true;}, 5000);
return 'installed';
})()

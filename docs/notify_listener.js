(function() {
if (window.__museNotifyInstalled) return 'installed';
var bridge = window.MuseFloatNotify;
if (!bridge || typeof bridge.onMonitorMessage!== 'function') return 'no-bridge';
window.__museNotifyInstalled = true;

var MARKER = '';
// 已见过的带标记消息哈希：基线（注入时页面上已有的）+ 本会话已上报的，
// 都记在这里，只对之后新出现的上报（自查 🔴3：切对话/历史加载不误弹）
// 记录在案（冷读 🟢7）：seen 无界增长，只记带标记消息的哈希、量级小；
// 原生侧还有一层持久化去重兜底，本轮不改。
var seen = {};
var baselineDone = false;
// 基线窗口（冷读 🔴1①）：注入后 5 秒内只记录不上报，慢渲染迟到的历史消息不误弹
var baselineUntil = Date.now() + 5000;
var lastHref = location.href;
var scanTimer = null;
var baselineTimer = null;
var recheckTimer = null;
// 已见块里文档顺序最靠后的一个元素（懒加载方向判定用，冷读 🔴1③）
var lastSeenEl = null;
// 流式稳定性待复查表：元素 -> 上次见到的文本长度（冷读 🟡3）
var pendingLens = [];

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
function findMarkerBlocks(roots) {
var out = [];
function consider(el) {
var tag = el.tagName;
if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'TEXTAREA' || tag === 'INPUT') return;
// 输入区里的文字不算消息（用户自己打的标记不弹）；
// 裸 contenteditable（空值）也可编辑，选择器不带 ="true"（冷读 🟡1 部分，
// 与 v1.5.1 冷读 🟢2 同一教训）
if (el.closest && el.closest('textarea, [contenteditable], form')) return;
// 能识别出是用户消息的跳过。现状（冷读 🟡1 部分）：data-role/data-author
// 是猜测属性，muse.ai 真实 DOM 未验证过，识别不出时靠标记约定
// （只有助手发标记）；真实判别特征待真机 DOM 定锚，本轮不动。
if (el.closest && el.closest('[data-role="user"], [data-author="user"]')) return;
// 预筛：textContent 不以标记开头直接跳过，不读 innerText
if ((el.textContent || '').trim().indexOf(MARKER)!== 0) return;
var t = (el.innerText || '').trim();
if (t.indexOf(MARKER)!== 0) return;
// 只留最深的：子元素也以标记开头时，父元素不算（预筛同样先用 textContent）
var deeper = false;
var kids = el.querySelectorAll('*');
for (var j = 0; j < kids.length; j++) {
if ((kids[j].textContent || '').trim().indexOf(MARKER)!== 0) continue;
if ((kids[j].innerText || '').trim().indexOf(MARKER) === 0) { deeper = true; break;}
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
if (!snippet) return;
// 令牌从 window 全局动态读（冷读 🟢6，记录在案）：主 frame 内页面自身脚本
// 也能读到并伪造监控通知，属已接受风险——令牌防的是跨域 iframe，不是页面本身。
try { bridge.onMonitorMessage(snippet, window.__museCopyToken);} catch (e) {}
}

function scan(silent, roots) {
var blocks = findMarkerBlocks(roots);
var fresh = [];
for (var i = 0; i < blocks.length; i++) {
var b = blocks[i];
// 流式输出刚冒头时文本可能只有标记本身，等内容出来再判
if (b.text.length <= MARKER.length + 2) continue;
if (seen[hashOf(b.text)]) continue;
fresh.push(b);
}
if (!fresh.length) return;
// 基线期（注入后 5 秒内或切对话静默重扫）：只记录不上报（冷读 🔴1①）
if (silent ||!baselineDone || Date.now() < baselineUntil) {
for (var s = 0; s < fresh.length; s++) markSeen(fresh[s]);
return;
}
// 单次新增带标记块 >3 个视为整表/批量渲染（冷读 🔴1②）：只记 seen 不上报，
// 真新消息一次只来一条。
if (fresh.length > 3) {
for (var m = 0; m < fresh.length; m++) markSeen(fresh[m]);
return;
}
var needRecheck = false;
for (var n = 0; n < fresh.length; n++) {
var block = fresh[n];
// 向上懒加载的历史消息：只记 seen 不上报（冷读 🔴1③）
if (isHistoryBlock(block.el)) { markSeen(block); continue;}
// 流式稳定性（冷读 🟡3）：同一元素文本长度连续两次 scan 没变才上报，
// 避开半截文本先报、全文再报一次。页面“生成中”信号（停止按钮等）
// 要真机 DOM 才能定锚，本轮不做，先用长度复查兜底。
var stable = false;
for (var p = 0; p < pendingLens.length; p++) {
if (pendingLens[p].el === block.el) {
if (pendingLens[p].len === block.text.length) stable = true;
else pendingLens[p].len = block.text.length;
break;
}
}
if (stable) {
markSeen(block);
report(block);
} else {
if (p === pendingLens.length) pendingLens.push({ el: block.el, len: block.text.length});
needRecheck = true;
}
}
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
if (location.href !== lastHref) {
lastHref = location.href;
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
scanTimer = setTimeout(function() { scan(false, roots); }, 3000);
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
if (mut.addedNodes[j].nodeType === 1) roots.push(mut.addedNodes[j]);
}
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

'use strict';

// サーバーが HTML に埋め込んだ合言葉。API を呼ぶときに X-Token ヘッダーで送る
const TOKEN = document.querySelector('meta[name="app-token"]').content;
// 絞り込みの条件の名前（table:、where: など）。サーバーの SearchQuery が決めて、HTML に埋め込む。
// clauseKinds は句を指定する列の条件の名前から、その句（サーバーの名前）へ
const SYNTAX = JSON.parse(document.getElementById('search-syntax').textContent);
const TYPES = ['SELECT', 'INSERT', 'UPDATE', 'DELETE'];
// 文の書き方のまとまり: [名前, 表示する名前]
const SOURCES = SYNTAX.sourceGroups;
const $ = (id) => document.getElementById(id);

const ui = {
  generation: 0,        // 読み込んだ結果の世代。読み込み直すと増える
  hits: [],             // 検索結果（サーバーの順）
  total: 0,
  selectedIdx: null,    // 選んだ文の番号（サーバー側の一覧での位置）
  detail: null,         // 選んだ文の詳細
  analysisOf: '',       // 詳細の図に表示している文（世代と番号）
  expanded: new Set(),  // その図で「＋N」を押して、残りを並べた所
  view: 'sql',          // sql | raw
  listView: 'statements', // statements | tables | columns | impact
  marks: [],            // 詳細に表示した一致の要素（範囲ごとの先頭）
  markPos: -1,
  searchSeq: 0,
  detailSeq: 0,
  tablesSeq: 0,
  crud: null,           // テーブル（CRUD）の表のデータ
  crudSort: { key: 'total', desc: true },
  columnsSeq: 0,
  colview: null,        // 列の使われ方の表のデータ
  colSort: { key: 'total', desc: true },
  schema: null,         // 読み込んだ文に出てくるテーブルと列（条件を組み立てるときの候補）
  appState: null,
  pane: 'sql',          // 右の欄のタブ: sql | flow | source
  flow: null,           // 呼び出しの流れのタブに表示している文と、開いた段
  flowRoute: null,      // 影響範囲から、呼び出しの流れのタブで開くように頼まれた経路
  src: null,           // ソースのタブに表示しているファイル
  srcHist: [],          // ソースのタブで表示した場所（{ path, line, word, scrollTop, defs }）。戻る・進むに使う
  srcPos: -1,
  loading: false,       // 読み込みの進み具合を読んでいる途中か
  searchQ: null,        // 最後に送った検索の語
  searchGaps: null,     // 検索の結果に入っていない文の数（「ここに入っていません」の注記）
  searchProblems: [],   // 条件の句や値の打ち間違いの案内（サーバーの SearchQuery.problems）
  impact: null,         // 影響範囲の結果
  impactQuery: null,    // 影響範囲を調べた語
  builder: null,        // 「条件を組み立てる」のダイアログの条件
  pendingVar: null,     // 詳細を読み終えてから開く ${...} の変数の名前
  fileData: null,       // 文のファイルの中身（同じファイルと検索なら使い回す）
  fileKey: null,
  files: [],            // ファイルの一覧
  closedFolders: new Set(), // ファイルの一覧で閉じたフォルダ
};
const OPS = [['c', 'C', 'insert'], ['r', 'R', 'select'], ['u', 'U', 'update'], ['d', 'D', 'delete']];
const LIST_VIEWS = ['statements', 'tables', 'columns', 'impact'];
// 句（サーバーの名前）から、その句の絞り込みの条件の名前（WHERE → where）。句が 1 つの条件のうち、最初の名前を使う
const CLAUSE_KIND = {};
for (const [kind, clauses] of Object.entries(SYNTAX.clauseKinds)) {
  if (clauses.length === 1 && !(clauses[0] in CLAUSE_KIND)) CLAUSE_KIND[clauses[0]] = kind;
}
// 列を書いた句: [サーバーの名前, 表示する名前, 絞り込みの条件の名前（無ければ null）]
const CLAUSES = [
  ['SELECT', 'SELECT'], ['JOIN', 'JOIN'], ['WHERE', 'WHERE'], ['GROUP', 'GROUP BY'], ['HAVING', 'HAVING'],
  ['ORDER', 'ORDER BY'], ['SET', 'SET'], ['VALUE', '値'], ['OTHER', 'その他'],
].map(([k, label]) => [k, label, CLAUSE_KIND[k] || null]);
const CLAUSE_LABEL = Object.fromEntries(CLAUSES.map(([k, label]) => [k, label]));
// 表の見出しより幅に余裕のある所（メニュー、「条件を組み立てる」、ツールチップ）で使う、句の名前の言い換え
const COLUMN_CLAUSE_NAMES = { VALUE: 'SET の右辺・VALUES' };

/** 「WHERE に」「値に」のように、英字で終わる語のあとにだけ空白を入れて助詞を付ける */
function withParticle(word, particle) {
  return word + (/[A-Za-z]$/.test(word) ? ' ' : '') + particle;
}

// ---------------------------------------------------------------- API

// 呼び出しの木を作り終えるのを待つ時間の上限。作るのが終わらないときに、いつまでも送り直さない
const GRAPH_WAIT_LIMIT_MS = 10 * 60 * 1000;

/**
 * API を呼ぶ。呼び出しの木を作り終えるのを待つ API には、結果をまだ使うかを返す関数 wanted を渡す。待つあいだに
 * ほかの文やタブに移って結果を使わなくなったら、送り直すのをやめ、cancelled の付いた誤りにする（画面には出さない）
 */
async function api(path, params = {}, method = 'GET', wanted = null) {
  const body = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null) body.append(k, String(v));
  }
  let url = '/api/' + path;
  const opts = { method, headers: { 'X-Token': TOKEN } };
  if (method === 'GET') {
    const qs = body.toString();
    if (qs) url += '?' + qs;
  } else {
    opts.body = body;
  }
  let res;
  let data;
  // 呼び出しの木を作っている途中（202 と graphPending）は、作り終えるまで同じ要求を送り直す。大きなプロジェクトでは
  // はじめて作るのに 10 秒ほどかかるので、そのあいだは作っていることを出す
  const started = Date.now();
  for (let waited = 0; ; waited++) {
    try {
      res = await fetch(url, opts);
    } catch (e) {
      const err = new Error('アプリに接続できません。アプリが終了していないかを確かめてください。');
      err.status = 0;
      throw err;
    }
    const type = res.headers.get('Content-Type') || '';
    data = type.includes('json') ? await res.json() : await res.text();
    if (res.status !== 202 || !data || !data.graphPending) break;
    if (Date.now() - started > GRAPH_WAIT_LIMIT_MS) {
      const err = new Error('呼び出しの木を 10 分待っても作り終えないので、待つのをやめました。もう一度操作すると、続きを待ちます。');
      err.status = 0;
      throw err;
    }
    // トーストは 1.8 秒で消えるので、作り終えるまで 1.5 秒ごとに出し直す
    if (waited % 3 === 0) {
      toast(`呼び出しの木を作っています（${Math.round((Date.now() - started) / 1000)} 秒）。はじめてのときは時間がかかります…`);
    }
    await new Promise((resolve) => setTimeout(resolve, 500));
    if (wanted && !wanted()) {
      const err = new Error('ほかの操作に移ったので、待つのをやめました。');
      err.status = 0;
      err.cancelled = true;
      throw err;
    }
  }
  if (!res.ok) {
    const err = new Error((data && data.error) || ('HTTP ' + res.status));
    err.status = res.status;
    throw err;
  }
  return data;
}

function searchParams() {
  return {
    q: $('q').value,
    mode: currentMode(),
    case: $('opt-case').checked ? 1 : 0,
    word: $('opt-word').checked ? 1 : 0,
    ids: $('opt-ids').checked ? 1 : 0,
    types: TYPES.filter((t) => chipOn(typeChip(t))).join(','),
    without: SOURCES.filter(([k]) => !chipOn(sourceChip(k))).map(([k]) => k).join(','),
    sort: $('sort').value,
  };
}

// 名前の中の数字を数として比べる（tbl_2 を tbl_10 より前にする）
const nameCollator = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });
function byName(a, b) {
  return nameCollator.compare(a.name, b.name);
}

// ---------------------------------------------------------------- 表示の部品

function el(tag, attrs = {}, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === 'class') e.className = v;
    else if (k === 'text') e.textContent = v;
    else if (k === 'act') e.actTarget = v; // 右クリックのメニューと操作の案内に使う
    else if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else e.setAttribute(k, v);
  }
  for (const c of children) {
    if (c !== null && c !== undefined) e.append(c);
  }
  return e;
}

/** index.html の先頭に並べたアイコン（i-copy など）を使う svg */
function icon(name) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('class', 'icon');
  svg.setAttribute('aria-hidden', 'true');
  const use = document.createElementNS(ns, 'use');
  use.setAttribute('href', '#i-' + name);
  svg.append(use);
  return svg;
}

/** 絵だけのボタン。label は読み上げとツールチップに使う */
function iconButton(name, label, onclick, attrs = {}) {
  return el('button', {
    type: 'button', class: 'icon-only', 'aria-label': label, 'data-tip': label, ...attrs,
    onclick: (e) => { e.stopPropagation(); onclick(e); },
  }, icon(name));
}

/**
 * nodes が max 個より多ければ、残りを「＋12」のボタンにまとめる。押すと、その場所に残りを並べる。wrap はボタンを入れる要素を作る。
 * name は詳細の図の中での名前。押したことを ui.expanded に残し、同じ文の図を作り直しても並べたままにする
 */
function withMore(nodes, max, wrap = (b) => b, name = '') {
  // 残りが 1 個だけなら、ボタンにしても場所が空かない
  if (nodes.length <= max + 1 || (name && ui.expanded.has(name))) return nodes;
  const rest = nodes.slice(max);
  const label = `残りの ${rest.length} 個を表示`;
  const holder = wrap(el('button', {
    type: 'button', class: 'more-btn', text: `＋${rest.length}`, 'aria-label': label, 'data-tip': label,
    onclick: (e) => {
      e.stopPropagation();
      if (name) ui.expanded.add(name);
      holder.replaceWith(...rest);
      const next = rest[0].matches('button, [tabindex]') ? rest[0] : rest[0].querySelector('button, [tabindex]');
      if (next) next.focus();
    },
  }));
  return [...nodes.slice(0, max), holder];
}

let toastTimer = null;
function toast(message, isError = false) {
  const t = $('toast');
  // モーダルのダイアログ（大きく表示など）は一番手前に出るので、開いていればダイアログの中に出す
  const host = document.querySelector('dialog[open]') || document.body;
  if (t.parentNode !== host) host.append(t);
  t.textContent = message;
  t.classList.toggle('error', isError);
  t.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove('show'), isError ? 6000 : 1800);
}

function setStatus(text) {
  $('status').textContent = text;
}

/** パスの最後のフォルダの名前（C:\work\app なら app） */
function folderName(path) {
  const parts = path.replace(/[\\/]+$/, '').split(/[\\/]/);
  return parts[parts.length - 1] || path;
}

/** フォルダの欄にパスを入れ、長くて欄に入らなければ、末尾のフォルダの名前が見えるように右端を表示する */
function setFolderValue(path) {
  const input = $('folder');
  input.value = path;
  input.scrollLeft = input.scrollWidth;
}

/** 文字列の一部に <mark> を付けて要素に入れる。ranges は [開始, 終了] の配列 */
function appendHighlighted(parent, text, ranges) {
  let pos = 0;
  for (const [s, e] of ranges || []) {
    if (s > pos) parent.append(text.slice(pos, s));
    parent.append(el('mark', { text: text.slice(s, e) }));
    pos = e;
  }
  if (pos < text.length) parent.append(text.slice(pos));
}

// SQL だけでは決まらず、候補として数えた操作の説明。MySQL の UPDATE a JOIN b SET total = 1 のように、
// SET の列にテーブルを付けていないと、どのテーブルを更新するかが決まらない
const TENTATIVE_NOTE = 'SET の列にテーブルの名前が無く、どのテーブルを更新するかが SQL だけでは決まらないので、候補として数えています';

/** テーブルに対する操作の印。候補として数えた操作（t.tentative）は、枠だけの「U?」にして確定した操作と見分けられるようにする */
function opBadges(t, words = false) {
  const tentative = t.tentative || '';
  return el('span', { class: 'ops' }, ...[...t.ops].map((o) => {
    const maybe = tentative.includes(o);
    return el('span', { class: 'op op-' + o + (maybe ? ' op-tentative' : ''), text: o + (maybe ? '?' : '') },
      words ? el('span', { class: 'op-word', text: ' ' + opsTitle(o) }) : null);
  }));
}

function opsTip(t) {
  const tentative = t.tentative || '';
  const sure = [...t.ops].filter((o) => !tentative.includes(o)).join('');
  return `${t.name}（${opsTitle(sure)}）`
    + (tentative ? `\n${opsTitle(tentative)}かもしれません: ${TENTATIVE_NOTE}` : '');
}

/** 一覧の行に出す、テーブル名と操作（例: users と "CU"）の小さな札 */
function tableChip(t) {
  return el('span', { class: 'tchip', title: opsTip(t), act: { kind: 'table', name: t.name } },
    icon('table'), el('span', { class: 'tname', text: t.name }), opBadges(t));
}

function opsTitle(ops) {
  const names = { C: '作る', R: '読む', U: '更新する', D: '削除する' };
  return [...ops].map((o) => names[o]).join('・');
}

/** 検索欄に「名前:値」の絞り込みの条件を足して検索する。negate なら先頭に - を付ける */
function addFilter(kind, value, negate = false) {
  const v = /\s/.test(value) ? `"${value}"` : value;
  addTerm(`${negate ? '-' : ''}${kind}:${v}`, true);
}

/** 検索欄に語を足して検索する。空白を含む語は " で囲む。filter なら絞り込みの条件 */
function addTerm(term, filter = false) {
  const token = !filter && /\s/.test(term) ? `"${term.replace(/"/g, '')}"` : term;
  const q = $('q').value.trim();
  const terms = q ? splitTerms(q) : [];
  if (!terms.includes(token)) terms.push(token);
  $('q').value = terms.join(' ');
  // 大きく表示しているときは、絞り込んだ一覧が見えるように閉じる
  closeViewer();
  if (currentMode() === 'regex') {
    setMode('all');
    toast(filter ? '絞り込みの条件は正規表現の検索では使えないので、「すべての語」に切り替えました'
      : '語を足したので、「すべての語」の検索に切り替えました');
  }
  setListView('statements');
  runSearch();
  // 押した所から離れた検索欄に条件が増えるので、増えた場所を一瞬光らせる
  const box = $('active-filters');
  box.classList.remove('flash');
  void box.offsetWidth;
  box.classList.add('flash');
}

async function copyText(text, label) {
  try {
    await navigator.clipboard.writeText(text);
    toast(label + 'をコピーしました');
  } catch (e) {
    toast('コピーできませんでした: ' + e.message, true);
  }
}

// ---------------------------------------------------------------- 読み込み

async function refreshState() {
  const s = await api('state');
  ui.appState = s;
  const list = $('recent-folders');
  list.replaceChildren(...(s.recentFolders || []).map((f) => el('option', { value: f })));
  const count = s.warnings || 0;
  $('warnings-btn').hidden = count === 0;
  $('warnings-count').textContent = count;
  const notes = s.notes || 0;
  $('notes-btn').hidden = notes === 0;
  $('notes-count').textContent = notes;
  setLoaded(!!s.generation);
  if (s.generation) {
    // 件数は左のステータスに出すので、ここには読み込んだフォルダとファイルの数を出す
    const files = `mapper XML ${s.mapperFiles} ファイル` + (s.javaFiles ? `・Java ${s.javaFiles} ファイル` : '');
    $('loaded-at').textContent = `${folderName(s.root)}（${files}）／ ${s.loadedAt} に読み込み`;
    $('loaded-at').title = s.root;
  }
  return s;
}

/**
 * 読み込む前は、検索の欄と一覧のタブを押せなくし、フォルダの欄を目立たせる。
 * 読み込んだあとは、すべて押せるようにする
 */
function setLoaded(loaded) {
  document.body.classList.toggle('unloaded', !loaded);
  for (const id of ['q', 'builder-btn', 'history-btn', 'export-btn']) $(id).disabled = !loaded;
}

async function startLoad(folder) {
  // 読み込みの途中に最近のフォルダや Enter で読み込みを重ねて始めると、進み具合を 2 つの処理で読み合う
  if (ui.loading) {
    // 読み込みの途中にほかのフォルダを選んだときは、読み込まなかったことを知らせる
    const next = (folder || '').trim();
    if (next && next !== ui.loadingFolder) toast('読み込みの途中なので、このフォルダは読み込んでいません。終わってからもう一度読み込んでください。', true);
    return;
  }
  folder = (folder || '').trim();
  if (!folder) {
    toast('フォルダを指定してください。', true);
    $('folder').focus();
    return;
  }
  // 読み込みを始める要求を送ったときから、重ねて始めないようにする（応答を待つあいだに Enter を続けて押しても送らない）
  ui.loading = true;
  ui.loadingFolder = folder;
  try {
    try {
      await api('load', { folder }, 'POST');
    } catch (e) {
      toast(e.message, true);
      return;
    }
    showLoading(true, '読み込みを始めています');
    await pollLoad();
  } finally {
    ui.loading = false;
  }
}

async function waitForLoad() {
  if (ui.loading) return;
  ui.loading = true;
  try {
    await pollLoad();
  } finally {
    ui.loading = false;
  }
}

/** 読み込みが終わるまで、進み具合を 0.25 秒ごとに読んで表示する */
async function pollLoad() {
  for (;;) {
    let s;
    try {
      s = await refreshState();
    } catch (e) {
      showLoading(false);
      toast(e.message, true);
      return;
    }
    if (!s.loading) {
      showLoading(false);
      if (s.error) {
        setStatus('読み込めませんでした。');
        toast(s.error, true);
        return;
      }
      setFolderValue(s.root);
      ui.generation = s.generation;
      ui.selectedIdx = null;
      await runSearch();
      // お知らせは対応の要らない説明なので、トーストでは知らせない
      if (s.warnings) toast(`読み込みました。確認が必要な警告が ${s.warnings} 件あります（右上の「警告」で確認できます）`);
      return;
    }
    $('loading-text').textContent = s.progress || '読み込み中…';
    await new Promise((r) => setTimeout(r, 250));
  }
}

function showLoading(show, text) {
  $('loading').hidden = !show;
  if (show) setStatus('読み込んでいます…');
  $('load').disabled = show;
  $('browse').disabled = show;
  if (text) $('loading-text').textContent = text;
}

async function browseFolder() {
  // フォルダを選ぶダイアログを開いているあいだは、ボタンを押せなくする（2 つ目のダイアログを開かない）
  const button = $('browse');
  if (button.disabled) return;
  button.disabled = true;
  try {
    const r = await api('choose-folder', { current: $('folder').value }, 'POST');
    button.disabled = false;
    if (r.folder) {
      $('folder').value = r.folder;
      await startLoad(r.folder);
    }
  } catch (e) {
    button.disabled = false;
    toast(e.message, true);
  }
}

// ---------------------------------------------------------------- 検索

let searchTimer = null;
function scheduleSearch(delay = 150) {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(() => runSearch(), delay);
}

/**
 * 検索して結果を表示する。履歴には、条件に誤りが無いと分かってから足す。record が true なら（Enter や履歴から戻したとき）
 * すぐに足し、そうでなければ入力が落ち着いてから足す
 */
async function runSearch(record = false) {
  clearTimeout(searchTimer);
  clearTimeout(historyTimer);
  showSide('list');
  saveHash();
  renderOptionsSummary();
  renderActiveFilters();
  if (!ui.generation) {
    renderEmpty();
    return;
  }
  const seq = ++ui.searchSeq;
  const q = $('q').value;
  // 履歴には、この検索で送った条件を残す。応答を待つあいだに入力欄を書き換えても、確かめていない条件は残さない
  const sent = { q: q.trim(), hash: searchHash() };
  let r;
  try {
    r = await api('search', searchParams());
  } catch (e) {
    if (seq !== ui.searchSeq) return;
    if (e.status !== 422) {
      toast(e.message, true);
      return;
    }
    // 正規表現の検索を時間の上限で打ち切った。正しくない正規表現と同じように、前の結果を消して知らせる
    r = { generation: ui.generation, error: e.message };
  }
  if (seq !== ui.searchSeq) return; // あとから送った検索の結果を優先する
  if (r.generation !== ui.generation) {
    // ほかのタブで読み込み直したときは、状態を取り直す
    const s = await refreshState();
    ui.generation = s.generation || 0;
    $('folder').value = s.root || $('folder').value;
    return runSearch(record);
  }
  const err = $('search-error');
  if (r.error) {
    err.textContent = r.error;
    err.hidden = false;
    ui.hits = [];
    $('results').replaceChildren();
    $('results').hidden = true;
    $('results-gap').hidden = true;
    $('crud').hidden = true;
    $('colview').hidden = true;
    $('impact').hidden = true;
    $('search-hint').hidden = true;
    $('results-empty').replaceChildren(el('div', { text: '検索の条件を直すと、結果を表示します。' }));
    $('results-empty').hidden = false;
    $('result-summary').textContent = '';
    setStatus(r.error);
    // 前の結果の件数や 0 と取り違えないように、数えていないことを示す
    for (const c of document.querySelectorAll('.options .chip')) if (c.querySelector('.count')) setChipCount(c, '–');
    ui.selectedIdx = null;
    showDetail(null);
    return;
  }
  err.hidden = true;
  if (record) recordHistory(sent);
  else scheduleHistory(sent);
  ui.hits = r.hits;
  ui.total = r.total;
  renderDetailScope();
  for (const t of TYPES) {
    setChipCount(typeChip(t), r.typeCounts ? r.typeCounts[t] : '');
  }
  renderSourceChips(r.sourceCounts || {});
  ui.searchQ = q;
  renderResults(r);
  renderTableHint(q);
  loadFiles();
  if (ui.listView === 'tables') loadTables();
  if (ui.listView === 'columns') loadColumns();
  if (ui.listView === 'impact') loadImpact();
}

/**
 * 「名前:値」の形の語で、名前が絞り込みの条件の名前ではなく、条件の名前の打ち間違いに見える（tabel:users）ときの、
 * 検索欄の下の案内。ただの検索語として探していることと、近い条件の名前に直すボタンを出す。無ければ null。
 * SQL の中の「a::int」のような語で案内を出さないように、2 字までの違いで近い条件の名前があるときだけ出す
 */
function unknownKindHint(q) {
  for (const term of splitTerms(q.trim())) {
    const m = /^(-?)([A-Za-z]{3,}):(.+)$/.exec(term);
    if (!m || isFilterTerm(term)) continue;
    const kind = m[2].toLowerCase();
    let best = null;
    let bestDist = 3;
    for (const k of FILTER_KINDS) {
      const d = editDistance(kind, k);
      if (d < bestDist) {
        best = k;
        bestDist = d;
      }
    }
    if (!best) continue;
    const fixed = `${m[1]}${best}:${m[3]}`;
    return [
      el('span', { text: `「${m[2]}:」は絞り込みの条件の名前ではないので、${term} をただの語として探しています。` }),
      el('button', {
        type: 'button', class: 'linkish', text: `${fixed} にする`,
        onclick: () => {
          $('q').value = splitTerms($('q').value.trim()).map((t) => (t === term ? fixed : t)).join(' ');
          runSearch();
        },
      }),
    ];
  }
  return null;
}

/** 2 つの語の編集距離（1 字の挿入、削除、置き換え、隣どうしの入れ替えを 1 と数える） */
function editDistance(a, b) {
  const d = Array.from({ length: a.length + 1 }, (_, i) => [i, ...Array(b.length).fill(0)]);
  for (let j = 1; j <= b.length; j++) d[0][j] = j;
  for (let i = 1; i <= a.length; i++) {
    for (let j = 1; j <= b.length; j++) {
      d[i][j] = Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + (a[i - 1] === b[j - 1] ? 0 : 1));
      if (i > 1 && j > 1 && a[i - 1] === b[j - 2] && a[i - 2] === b[j - 1]) d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
    }
  }
  return d[a.length][b.length];
}

/**
 * 検索語がテーブルの名前と同じで、ほかのテーブルの名前にも含まれる（sys_user と sys_user_role）ときに、
 * table: の条件でそのテーブルだけに絞り込めることを、検索欄の下に出す。検索語は名前の一部にも一致するので、
 * 似た名前のテーブルを使う文も一覧に入る。条件の名前の打ち間違い（unknownKindHint）があれば、そちらを先に出す
 */
async function renderTableHint(q) {
  const box = $('search-hint');
  box.hidden = true;
  if (currentMode() === 'regex') return;
  const typo = unknownKindHint(q);
  if (typo) {
    box.replaceChildren(...typo);
    box.hidden = false;
    return;
  }
  if ($('opt-word').checked) return;
  // 「どれかの語」で探すときに語を table: の条件にすると、ほかの語とのどれかではなく、ほかの語とすべてを満たす文になり、
  // ボタンの文言と違う結果になる
  if (currentMode() === 'any' && includeTerms(q).length > 1) return;
  await ensureSchema();
  if (!ui.schema || q !== ui.searchQ) return;
  const names = ui.schema.tables.map((t) => t.name);
  const lower = names.map((n) => n.toLowerCase());
  for (const term of splitTerms(q.trim())) {
    // 条件、語句、除く語は見ない
    if (/[:"]/.test(term) || term.startsWith('-')) continue;
    const word = term.toLowerCase();
    const i = lower.indexOf(word);
    if (i < 0) continue;
    const others = names.filter((n, j) => j !== i && lower[j].includes(word));
    if (!others.length) continue;
    const name = names[i];
    const examples = others.slice(0, 2).join('、') + (others.length > 2 ? ' など' : '');
    box.replaceChildren(
      el('span', { text: `${examples}を使う文も一致しています。` }),
      el('button', {
        type: 'button', class: 'linkish', text: `${name} を使う文だけにする（table:${name}）`,
        onclick: () => {
          $('q').value = splitTerms($('q').value.trim()).filter((t) => t !== term).join(' ');
          addFilter('table', name);
        },
      }));
    box.hidden = false;
    return;
  }
}

// ---------------------------------------------------------------- テーブル（CRUD）の表

function setListView(view) {
  ui.listView = view;
  localStorage.setItem('listView', view);
  for (const b of $('list-view').querySelectorAll('button[data-list]')) {
    b.setAttribute('aria-selected', String(b.dataset.list === view));
  }
  const statements = view === 'statements';
  $('crud').hidden = view !== 'tables' || !ui.generation;
  $('colview').hidden = view !== 'columns' || !ui.generation;
  $('impact').hidden = view !== 'impact' || !ui.generation;
  $('sort-label').hidden = !statements;
  $('export-btn').title = EXPORT_TITLE[view];
  if (!statements) {
    $('results').hidden = true;
    $('results-empty').hidden = true;
    $('results-gap').hidden = true;
  } else if (ui.generation) {
    renderResultsGap();
    $('results').hidden = ui.hits.length === 0;
    $('results-empty').hidden = ui.hits.length > 0;
  }
  renderDetailScope();
}

// 集計の表の呼び名。表と詳細の欄の対象の違いを、詳細のタブの右の札で説明するのに使う
const LIST_VIEW_NAMES = { tables: 'CRUD 表', columns: '列の使われ方の表', impact: '影響範囲' };

/**
 * 集計の表（CRUD 表、列の使われ方の表、影響範囲）を開いているときに、詳細のタブの右に「一覧で選んだ 1 文」の札を出す。
 * 表は一致した文の全体の集計なので、詳細の文の集計だと読み違えないようにする。詳しい説明は、札にマウスを乗せると出す
 */
function renderDetailScope() {
  const box = $('detail-scope');
  const name = LIST_VIEW_NAMES[ui.listView];
  const selected = ui.detail && ui.selectedIdx !== null;
  box.hidden = !name || !selected || !ui.generation;
  if (box.hidden) return;
  box.textContent = '一覧で選んだ 1 文';
  box.title = `${name}は、検索に一致した ${ui.total} 件の文を数えています。この欄の SQL は、SQL の一覧で選んだ 1 文（${ui.detail.fullId}）だけのものです。`;
}

async function loadTables() {
  if (!ui.generation) return;
  const seq = ++ui.tablesSeq;
  let r;
  try {
    r = await api('tables', searchParams());
  } catch (e) {
    if (seq === ui.tablesSeq) toast(e.message, true);
    return;
  }
  if (seq !== ui.tablesSeq) return;
  // ほかのタブで読み込み直したあとの応答は、前のフォルダの結果の横に出さず、検索からやり直す
  if (r.generation !== ui.generation) return runSearch();
  if (r.error) return;
  ui.crud = r;
  renderTables();
}

function renderTables() {
  const r = ui.crud;
  if (!r) return;
  $('crud').hidden = ui.listView !== 'tables';
  const summary = $('crud-summary');
  summary.replaceChildren(`一致した文 ${r.statements} 件が使うテーブル: ${r.tableCount} 個`
    + (r.truncated ? `（多い順に ${r.rows.length} 個を表示）` : ''));
  if (r.unparsed) {
    summary.append(el('br'), `うち ${r.unparsed} 件の文は構文解析できませんでした。これらの文のテーブルは FROM などの直後の名前から推定しています。`,
      el('button', { type: 'button', class: 'linkish', text: 'その文を見る', onclick: () => addFilter('parse', 'ng') }));
  }
  summary.append(...gapNotes('tables', r.gaps));
  const f = $('crud-filter').value.trim().toLowerCase();
  const { key, desc } = ui.crudSort;
  const rows = r.rows.filter((row) => !f || row.name.toLowerCase().includes(f));
  rows.sort((a, b) => {
    const x = key === 'name' ? byName(a, b) : a[key] - b[key];
    return (desc ? -x : x) || byName(a, b);
  });
  for (const th of document.querySelectorAll('#crud th')) {
    th.setAttribute('aria-sort', th.dataset.sort === key ? (desc ? 'descending' : 'ascending') : 'none');
  }
  const cell = (row, k, label, kind) => {
    const n = row[k];
    if (!n) return el('td', { class: 'num zero', text: '' });
    // そのうち、候補として数えただけの文の数
    const maybe = (row.tentative && row.tentative[k]) || 0;
    return el('td', { class: 'num' }, el('button', {
      // 確定した文の数と、候補として数えた文の数を分けて書く（9+1?。すべて候補なら 1?）
      type: 'button', class: 'count op-' + label + (maybe ? ' has-tentative' : ''),
      text: !maybe ? String(n) : maybe < n ? `${n - maybe}+${maybe}?` : `${n}?`,
      title: `${row.name} を${opsTitle(label)}文 ${n} 件に絞り込む（${kind}:${row.name}）`
        + (maybe ? `\nうち ${maybe} 件は${opsTitle(label)}かもしれない文です。${TENTATIVE_NOTE}` : ''),
      act: { kind: 'table', name: row.name, click: kind },
      onclick: () => addFilter(kind, row.name),
    }));
  };
  $('crud-body').replaceChildren(...rows.map((row) => el('tr', {},
    el('td', { class: 'name' }, dynamicNameTag(row.name), el('button', {
      type: 'button', class: 'tname-btn mono', text: row.name, title: `${row.name} を使う文に絞り込む（table:${row.name}）`,
      act: { kind: 'table', name: row.name, click: 'table' },
      onclick: () => addFilter('table', row.name),
    })),
    ...OPS.map(([k, label, kind]) => cell(row, k, label, kind)),
    el('td', { class: 'num total', text: String(row.total) }))));
  if (!rows.length) {
    $('crud-body').replaceChildren(el('tr', {}, el('td', { colspan: '6', class: 'none', text: 'テーブルはありません。' })));
  }
}

/**
 * CRUD 表と列の使われ方の表で、${...} で受け取る名前（${table}）の前に付ける印。実在のテーブルや列と
 * 読み違えないようにする。${...} を含まない名前では null
 */
function dynamicNameTag(name) {
  if (!name.includes('${')) return null;
  return el('span', {
    class: 'dyn-tag', text: '変数',
    'data-tip': '${...} で受け取る名前で、実際のテーブルや列の名前ではありません。'
      + '呼び出し元が渡す値の分かった文は、その値の名前の行にも数えています。',
  });
}

// ---------------------------------------------------------------- 列の使われ方の表

let columnsTimer = null;
async function loadColumns() {
  if (!ui.generation) return;
  clearTimeout(columnsTimer);
  const seq = ++ui.columnsSeq;
  ensureSchema();
  let r;
  try {
    r = await api('columns', { ...searchParams(), table: $('colview-table').value.trim() });
  } catch (e) {
    if (seq === ui.columnsSeq) toast(e.message, true);
    return;
  }
  if (seq !== ui.columnsSeq) return;
  if (r.generation !== ui.generation) return runSearch();
  if (r.error) return;
  ui.colview = r;
  renderColumns();
}

/** 「?.列」はテーブルが決まらない列。絞り込みの条件では、列の名前だけで探す */
// 列の使われ方の表の行の名前を、col: の値にする。「?.email」は、サーバーがどのテーブルの列かが決まらない列だけに
// 一致させるので、そのまま渡す（列の名前だけにすると、テーブルの決まった email の列も数え、表の件数と食い違う）
function columnFilterValue(name) {
  return name;
}

function renderColumns() {
  const r = ui.colview;
  if (!r) return;
  $('colview').hidden = ui.listView !== 'columns';
  const table = $('colview-table').value.trim();
  const summary = $('colview-summary');
  summary.replaceChildren(`一致した文 ${r.statements} 件が使う${table ? ` ${table} の` : ''}列: ${r.columnCount} 個`
    + (r.truncated ? `（多い順に ${r.rows.length} 個を表示）` : ''));
  if (r.unparsed) {
    summary.append(el('br'), `うち ${r.unparsed} 件の文は構文解析できなかったので、列を数えていません。`,
      el('button', { type: 'button', class: 'linkish', text: 'その文を見る', onclick: () => addFilter('parse', 'ng') }));
  }
  summary.append(...gapNotes('columns', r.gaps));
  // 列の名前の読み方は、表の上を短くするために、表の下の注記に書く
  const notes = ['副問い合わせの中の列は外側の句にも数えます。'];
  if (r.rows.some((row) => row.name.startsWith('?.'))) {
    notes.push('「?.列」は、どのテーブルの列かが決まらない列です（FROM と JOIN にテーブルなどを 2 つ以上書いた SELECT で、テーブルを付けずに書いた列など）。');
  }
  if (r.rows.some((row) => row.name.endsWith('.*'))) {
    notes.push('「テーブル.*」は SELECT * や列を書かない INSERT で、テーブルのすべての列を読み書きすることを表します。');
  }
  $('colview-note').replaceChildren(...notes.flatMap((n, i) => (i ? [el('br'), n] : [n])));
  const f = $('colview-filter').value.trim().toLowerCase();
  const { key, desc } = ui.colSort;
  const rows = r.rows.filter((row) => !f || row.name.toLowerCase().includes(f));
  rows.sort((a, b) => {
    const x = key === 'name' ? byName(a, b) : a[key] - b[key];
    return (desc ? -x : x) || byName(a, b);
  });
  for (const th of document.querySelectorAll('#colview th')) {
    th.setAttribute('aria-sort', th.dataset.sort === key ? (desc ? 'descending' : 'ascending') : 'none');
  }
  const shown = CLAUSES.filter(([k]) => k !== 'OTHER');
  const rowClauses = (row) => shown.filter(([k]) => row[k.toLowerCase()]).map(([k]) => k);
  const cell = (row, clause, label, kind) => {
    const n = row[clause.toLowerCase()];
    if (!n) return el('td', { class: 'num zero', text: '' });
    const value = columnFilterValue(row.name);
    // テーブル.* の条件は、そのテーブルの列を名前で書いた文にも一致するので、件数は表の数と合わないことがある
    const title = row.name.endsWith('.*')
      ? `${withParticle(label, 'に')} ${row.name.slice(0, -2)} のどれかの列を書いた文に絞り込む（${kind}:${value}）`
      : `${withParticle(label, 'に')} ${row.name} を書いた文 ${n} 件に絞り込む（${kind}:${value}）`;
    return el('td', { class: 'num' }, el('button', {
      type: 'button', class: 'count clause', text: String(n),
      title,
      act: { kind: 'col', name: row.name, clauses: rowClauses(row), click: kind },
      onclick: () => addFilter(kind, value),
    }));
  };
  $('colview-body').replaceChildren(...rows.map((row) => el('tr', {},
    el('td', { class: 'name' }, dynamicNameTag(row.name), el('button', {
      type: 'button', class: 'tname-btn mono', text: row.name,
      title: row.name.endsWith('.*')
        ? `${row.name.slice(0, -2)} のどれかの列を使う文に絞り込む（col:${row.name}）`
        : `${row.name} を使う文に絞り込む（col:${columnFilterValue(row.name)}）`,
      act: { kind: 'col', name: row.name, clauses: rowClauses(row), click: 'col' },
      onclick: () => addFilter('col', columnFilterValue(row.name)),
    })),
    ...shown.map(([k, label, kind]) => cell(row, k, label, kind)),
    el('td', { class: 'num total', text: String(row.total) }))));
  if (!rows.length) {
    $('colview-body').replaceChildren(el('tr', {}, el('td', { colspan: String(shown.length + 2), class: 'none', text: '列はありません。' })));
  }
}

// ---------------------------------------------------------------- 影響範囲

// 経路の上の端の種類。入口の種類（サーバーの CallGraph.EntryKind）のあとに、入口でないものを並べる
const IMPACT_GROUPS = [
  ['HTTP', 'API'], ['SCHEDULED', '定期実行'], ['BATCH', 'バッチ'], ['LISTENER', 'イベント'], ['STARTUP', '起動時'], ['ASPECT', 'AOP'],
  ['MAIN', 'main'], ['TEST', 'テスト'],
  ['NO_CALLER', '呼び出し元が見つからないメソッド'], ['DEPTH', '深さの上限でたどるのをやめたメソッド'],
];
let impactSeq = 0;

async function loadImpact() {
  if (!ui.generation) return;
  const seq = ++impactSeq;
  const body = $('impact-body');
  if (!ui.impact || ui.impact.generation !== ui.generation) {
    // はじめて調べるときは、Java のソースをすべて解析するので時間がかかる
    body.replaceChildren(el('div', { class: 'impact-loading' }, el('div', { class: 'spinner' }),
      el('div', { text: '呼び出し元をたどっています…' }),
      el('div', { class: 'note', text: 'はじめて調べるときは、Java のソースをすべて解析するので、時間がかかります。' })));
  } else {
    $('impact-summary').textContent = '呼び出し元をたどっています…';
  }
  // Markdown に書く検索の条件。結果を待つあいだに検索欄を書き換えても、調べたときの条件を書く
  const query = { q: $('q').value.trim(), excluded: excludedText() };
  let r;
  try {
    r = await api('impact', { ...searchParams(), gen: ui.generation }, 'GET',
      () => seq === impactSeq && ui.listView === 'impact');
  } catch (e) {
    // 影響範囲を開き直すと、もう一度調べる
    if (seq !== impactSeq || e.cancelled) return;
    if (e.status === 409) {
      const s = await refreshState();
      ui.generation = s.generation || 0;
      return runSearch();
    }
    ui.impact = null;
    $('impact-summary').textContent = '';
    body.replaceChildren(el('div', { class: 'code-msg', text: e.message }));
    return;
  }
  if (seq !== impactSeq) return;
  r.statementByIdx = new Map(r.statements.map((s) => [s.idx, s]));
  ui.impact = r;
  ui.impactQuery = query;
  renderImpact();
}

/** 経路の上の端を、種類ごとにまとめる。テストを含めないときは、テストの入口を除く */
function impactGroups(r) {
  const withTests = $('impact-tests').checked;
  const groups = new Map(IMPACT_GROUPS.map(([k]) => [k, []]));
  for (const t of r.tops) {
    const m = r.methods[t.method];
    const kind = t.kind === 'ENTRY' ? m.entry.kind : t.kind;
    if (kind === 'TEST' && !withTests) continue;
    groups.get(kind).push(t);
  }
  return groups;
}

/**
 * Java のコードに呼び出し元が見つからない文。呼び出し元があって経路が無い文（メソッドの外からの呼び出しだけの文や、
 * 上限でたどるのをやめた文）は入れない
 */
function impactStatementsWithoutCallers(r) {
  return r.statements.filter((s) => !s.callers.length);
}

function impactLimitNote(r) {
  return `呼び出しが多いので、途中でたどるのをやめた経路があります（深さ ${r.maxDepth} 段、1 つの文からたどるメソッド `
    + `${r.maxMethods.toLocaleString()} 個、経路 ${r.maxRoutes.toLocaleString()} 本まで）。`;
}

function renderImpact() {
  const r = ui.impact;
  if (!r) return;
  $('impact').hidden = ui.listView !== 'impact';
  const groups = impactGroups(r);
  const tests = r.tops.filter((t) => t.kind === 'ENTRY' && r.methods[t.method].entry.kind === 'TEST').length;
  const counts = IMPACT_GROUPS.filter(([k]) => k !== 'NO_CALLER' && k !== 'DEPTH' && groups.get(k).length)
    .map(([k, label]) => `${label} ${groups.get(k).length}`);
  const entries = counts.length ? counts.join('、') : 'なし';
  const summary = $('impact-summary');
  summary.replaceChildren(`一致した文 ${r.statementCount} 件から呼び出し元をさかのぼりました。入口: ${entries}`
    + `。たどったメソッド: ${Object.keys(r.methods).length} 個`);
  if (tests && !$('impact-tests').checked) summary.append(el('br'), `テストの入口 ${tests} 個は表示していません。`);
  if (r.statementsTruncated) {
    summary.append(el('br'), `文が多いので、ファイルの順に先頭の ${r.statements.length} 件だけを調べました。`);
  }
  if (r.truncated) summary.append(el('br'), impactLimitNote(r));
  summary.append(...gapNotes('impact', r.gaps));

  const body = [];
  for (const [kind, label] of IMPACT_GROUPS) {
    const tops = groups.get(kind);
    if (!tops.length) continue;
    const privates = kind === 'NO_CALLER' ? tops.filter((t) => r.methods[t.method].private).length : 0;
    body.push(el('h3', { class: 'imp-h', text: `${label}（${tops.length}${privates ? `、うち private ${privates}` : ''}）` }));
    body.push(el('div', { class: 'imp-tops' }, ...tops.map((t) => impactTop(r, t))));
  }
  const orphans = impactStatementsWithoutCallers(r);
  if (orphans.length) {
    body.push(el('h3', { class: 'imp-h', text: `呼び出し元が見つからない文（${orphans.length}）` }));
    body.push(el('ul', { class: 'imp-orphans' }, ...orphans.map((s) => el('li', {}, impactStatementButton(s)))));
  }
  body.push(el('h3', { class: 'imp-h', text: `文から呼び出し元へ（${r.statements.length}）` }));
  body.push(el('p', { class: 'note', text: '文を開くと、文を呼び出しているメソッドを表示します。メソッドを開くと、その呼び出し元を表示します。' }));
  body.push(el('div', { class: 'imp-tree' }, ...r.statements.map((s) => impactStatementTree(r, s))));
  if (!r.statements.length) body.push(el('p', { class: 'none', text: '検索に一致した文がありません。' }));
  $('impact-body').replaceChildren(...body);
}

/**
 * caller から callee への呼び出しで、実際に動くメソッドの候補の数。インターフェースや親クラスの型からの呼び出しで、
 * 実装が 2 個以上あれば、callee を呼ぶとは限らない
 */
function impactAlternatives(r, caller, callee) {
  let n = 0;
  for (const c of (r.methods[callee] && r.methods[callee].callers) || []) {
    if (c.method === caller) n = Math.max(n, c.alternatives || 0);
  }
  return n;
}

const IMPACT_MULTI_TIP = 'インターフェースや親クラスの型からの呼び出しです。実装が複数あるので、実際にこのメソッドを呼ぶとは限りません。';

function impactMultiBadge(n) {
  return n >= 2 ? el('span', { class: 'imp-multi', text: `実装 ${n} 個`, 'data-tip': IMPACT_MULTI_TIP }) : null;
}

const IMPACT_PRIVATE_NOTE = '同じクラスの中からしか呼べないので、呼び出し元が見つからなければ、使われていない'
  + '（デッドコードの）可能性が高いです。ただし、直列化の readObject のように JVM が呼ぶメソッドや、'
  + 'フレームワークがアノテーションを見てリフレクションで呼ぶメソッドは、コードに呼び出しが無くても呼ばれます。';
const IMPACT_PRIVATE_TIP = `private のメソッドです。${IMPACT_PRIVATE_NOTE}`;

/** 呼び出し元が見つからない private のメソッドの印 */
function impactPrivateBadge(m) {
  return m.private ? el('span', { class: 'imp-private', text: 'private', 'data-tip': IMPACT_PRIVATE_TIP }) : null;
}

/**
 * 「A → B → 文」の形の経路の文字列。実装が複数ある呼び出しは「→（実装 2 個）」と書く。
 * via（resultMap のネストした select でこの文を実行する文）があれば「A → B → via（resultMap） → 文」と書く。
 * note（B がこの文を呼ぶとは限らない理由）があれば、B のあとの矢印を「→（namespace 不明）」にする
 */
function impactRouteText(r, path, statement, via, note) {
  let text = '';
  path.forEach((id, i) => {
    if (i > 0) {
      const n = impactAlternatives(r, path[i - 1], id);
      text += n >= 2 ? ` →（実装 ${n} 個） ` : ' → ';
    }
    text += r.methods[id].name;
  });
  let arrow = note ? ` →（${note}） ` : ' → ';
  if (via) {
    text += `${arrow}${via}（resultMap）`;
    arrow = ' → ';
  }
  return `${text}${arrow}${statement}`;
}

/** 呼び出しが文を呼ぶとは限らないときの印と、その説明。tip は印にマウスを乗せたとき、text は Markdown の注に出す */
const IMPACT_NOTES = {
  'namespace 不明': {
    tip: '共通の DAO が文の id の前に付ける namespace を、ソースから決められませんでした。'
      + '漏れを防ぐため、同じ id の文をすべて、この呼び出しの呼び出し先の候補にしています。この文を呼ぶとは限りません。',
    text: '共通の DAO が文の id の前に付ける namespace をソースから決められなかったので、'
      + '同じ id の文をすべて呼び出し先の候補にした呼び出しです。その文を呼ぶとは限りません。',
  },
  'オブジェクト不明': {
    tip: 'SqlUpdate や StoredProcedure などのオブジェクトが、どの文のものかを、ソースから 1 つに決められませんでした。'
      + '漏れを防ぐため、候補の文をすべて、この呼び出しの呼び出し先にしています。この文を呼ぶとは限りません。',
    text: 'SqlUpdate や StoredProcedure などのオブジェクトがどの文のものかをソースから 1 つに決められなかったので、'
      + '候補の文をすべて呼び出し先にした呼び出しです。その文を呼ぶとは限りません。'
      + 'ほかの所で SQL が変わることのあるオブジェクトと、子クラスが update などを書き換えているオブジェクトの呼び出しも入ります。',
  },
  '実装不明': {
    tip: 'SQL を渡して呼ぶメソッドを、子クラスか実装したクラスがオーバーライドしています。どのクラスのメソッドが動くかを、ソースから決められませんでした。'
      + '漏れを防ぐため、オーバーライドしたメソッドの文も、この呼び出しの呼び出し先にしています。この文を呼ぶとは限りません。',
    text: 'SQL を渡して呼ぶメソッドを子クラスか実装したクラスがオーバーライドしていて、どれが動くかをソースから決められなかったので、'
      + 'オーバーライドしたメソッドの文も呼び出し先にした呼び出しです。その文を呼ぶとは限りません。',
  },
};

/** 呼び出しが文を呼ぶとは限らないときの印（namespace 不明、オブジェクト不明、実装不明） */
function impactNoteBadge(note) {
  return note ? el('span', { class: 'imp-multi', text: note, 'data-tip': IMPACT_NOTES[note].tip }) : null;
}

/** 経路の上の端の 1 行。開くと、そこから文までの経路を表示する */
function impactTop(r, t) {
  const m = r.methods[t.method];
  const statements = new Set(t.routes.map((route) => route.idx));
  const head = m.entry
    ? [el('span', { class: 'imp-kind', text: m.entry.kindLabel }), el('span', { class: 'imp-label mono', text: m.entry.label })]
    : [];
  return el('details', { class: 'imp-top' },
    el('summary', {},
      ...head,
      impactMethodButton(m),
      t.kind === 'NO_CALLER' ? impactPrivateBadge(m) : null,
      el('span', { class: 'imp-count', text: `文 ${statements.size} 件` })),
    el('ul', { class: 'imp-routes' }, ...t.routes.map((route) => {
      const s = r.statementByIdx.get(route.idx);
      const parts = [];
      route.path.forEach((id, i) => {
        if (i > 0) {
          parts.push(el('span', { class: 'imp-arrow', text: '→' }));
          const multi = impactMultiBadge(impactAlternatives(r, route.path[i - 1], id));
          if (multi) parts.push(multi);
        }
        parts.push(impactMethodButton(r.methods[id]));
      });
      if (route.note) parts.push(el('span', { class: 'imp-arrow', text: '→' }), impactNoteBadge(route.note));
      if (route.via) parts.push(el('span', { class: 'imp-arrow', text: '→' }), impactViaBadge(route.via));
      parts.push(el('span', { class: 'imp-arrow', text: '→' }), impactStatementButton(s));
      parts.push(el('button', {
        type: 'button', class: 'linkish imp-flow', text: 'コードを読む',
        'data-tip': 'この経路のメソッドのコードを、詳細の欄の「呼び出しの流れ」のタブに、文に近いメソッドから順に並べます。',
        onclick: (e) => { e.preventDefault(); e.stopPropagation(); openFlowRoute(route.idx, route.path, route.via); },
      }));
      return el('li', {}, ...parts);
    })));
}

const IMPACT_VIA_TIP = 'コードが呼ぶのはこの文です。この文の resultMap に書いたネストした select'
  + '（<association select="..."> など）で、右の文も実行します。';

/** resultMap のネストした select で文を実行する文の印 */
function impactViaBadge(via) {
  return el('span', { class: 'imp-via mono', text: `${shortStatementId(via)}（resultMap）`, 'data-tip': `${via}\n${IMPACT_VIA_TIP}` });
}

function impactMethodButton(m, line) {
  return el('button', {
    type: 'button', class: 'imp-method mono', text: m.name,
    'data-tip': `${m.type}\n${m.file}:${line || m.line}\n押すと、このファイルのこの行を表示します。`,
    act: { kind: 'method', id: m.id, name: m.name, path: normPath(m.file), line: line || m.line, click: 'show' },
    onclick: (e) => { e.preventDefault(); e.stopPropagation(); showSource({ method: m.id, line: line || '' }); },
  });
}

/** 文の名前を、namespace の最後の部分と id にする（com.example.UserMapper.findById → UserMapper.findById） */
function shortStatementId(fullId) {
  const parts = fullId.split('.');
  return parts.length > 2 ? parts.slice(-2).join('.') : fullId;
}

function impactStatementButton(s) {
  return el('button', {
    type: 'button', class: 'imp-stmt',
    'data-tip': `${s.fullId}\n${s.file}:${s.line}\n押すと、この文を「SQL」のタブに表示します。`,
    act: { kind: 'statement', idx: s.idx, fullId: s.fullId, path: s.file, click: 'show' },
    onclick: (e) => { e.preventDefault(); e.stopPropagation(); select(s.idx, true); },
  }, el('span', { class: 'badge t-' + s.type, text: s.type }), el('span', { class: 'mono', text: ' ' + shortStatementId(s.fullId) }));
}

/** 文から呼び出し元をさかのぼる木。開いたときに、1 段ずつ作る */
function impactStatementTree(r, s) {
  const node = el('details', { class: 'imp-node' },
    el('summary', {}, impactStatementButton(s),
      el('span', { class: 'imp-count', text: s.callers.length ? `呼び出し元 ${s.callers.length}` : '呼び出し元なし' })));
  node.addEventListener('toggle', () => {
    if (!node.open || node.dataset.filled) return;
    node.dataset.filled = '1';
    const list = el('ul', { class: 'imp-children' });
    for (const c of s.callers) {
      if (c.method < 0) {
        list.append(el('li', { class: 'imp-leaf' }, `${c.file}:${c.line}（メソッドの外）`, impactNoteBadge(c.note)));
      } else {
        list.append(el('li', {}, impactMethodTree(r, c.method, c.line, new Set()), impactNoteBadge(c.note),
          c.via ? impactViaBadge(c.via) : null));
      }
    }
    if (!s.callers.length) {
      list.append(el('li', { class: 'imp-leaf', text: `Java のコードに呼び出し元が見つかりません。${CALLERS_NONE_NOTE}` }));
    }
    node.append(list);
  });
  return node;
}

/** alternatives は、このメソッドを呼ぶ側から見た、実際に動くメソッドの候補の数 */
function impactMethodTree(r, id, line, ancestors, alternatives) {
  const m = r.methods[id];
  const callers = m.callers || [];
  const badge = m.entry ? el('span', { class: 'imp-kind', text: m.entry.kindLabel, 'data-tip': m.entry.label }) : null;
  const multi = impactMultiBadge(alternatives || 0);
  const where = el('span', { class: 'imp-where mono', text: `${m.file.split(/[\\/]/).pop()}:${line}` });
  if (!callers.length || ancestors.has(id)) {
    const dead = !callers.length && !m.entry ? impactPrivateBadge(m) : null;
    return el('div', { class: 'imp-leafnode' }, impactMethodButton(m, line), badge, dead, multi, where,
      el('span', { class: 'imp-count', text: ancestors.has(id) ? '（くり返し）' : m.entry ? '' : '呼び出し元なし' }));
  }
  const node = el('details', { class: 'imp-node' },
    el('summary', {}, impactMethodButton(m, line), badge, multi, where,
      el('span', { class: 'imp-count', text: `呼び出し元 ${callers.length}` })));
  node.addEventListener('toggle', () => {
    if (!node.open || node.dataset.filled) return;
    node.dataset.filled = '1';
    const next = new Set(ancestors).add(id);
    node.append(el('ul', { class: 'imp-children' }, ...callers.map((c) => el('li', {},
      r.methods[c.method] ? impactMethodTree(r, c.method, c.line, next, c.alternatives)
        : el('span', { class: 'imp-leaf', text: '（上限に来たので、たどっていません）' })))));
  });
  return node;
}

/** Markdown のコードの囲み。中にバッククォートがあれば、それより長い囲みにする */
function mdCode(text) {
  const longest = Math.max(0, ...(String(text).match(/`+/g) || []).map((x) => x.length));
  if (!longest) return `\`${text}\``;
  const fence = '`'.repeat(longest + 1);
  return `${fence} ${text} ${fence}`;
}

/** Markdown の地の文に書く名前とパス。<init> が HTML のタグになったり、*b* や __a__ が強調になったりしないようにする */
function mdText(text) {
  // 英数字に挟まれた _ は強調にならないので、読みやすいようにそのまま書く
  return String(text).replace(/[\\`*<[\]]/g, '\\$&').replace(/(?<![\p{L}\p{N}])_|_(?![\p{L}\p{N}])/gu, '\\_');
}

/** 影響範囲を Markdown にする。Issue やレビューのコメントに貼る */
function impactMarkdown(r) {
  const q = ui.impactQuery || {};
  const lines = ['# 影響範囲', ''];
  lines.push(`- 検索: ${mdCode(q.q || '（すべて）')}${q.excluded ? `（${q.excluded} を除く）` : ''}`);
  lines.push(`- 一致した文: ${r.statementCount} 件${r.statementsTruncated ? `（先頭の ${r.statements.length} 件を調べた）` : ''}`);
  const groups = impactGroups(r);
  const stmt = (idx) => r.statementByIdx.get(idx);
  let multi = false;
  let privates = false;
  const notes = new Set();
  for (const [kind, label] of IMPACT_GROUPS) {
    const tops = groups.get(kind);
    if (!tops.length) continue;
    lines.push('', `## ${label}`, '');
    for (const t of tops) {
      const m = r.methods[t.method];
      const priv = kind === 'NO_CALLER' && m.private ? ' private' : '';
      if (priv) privates = true;
      lines.push(`- ${m.entry ? `${mdCode(m.entry.label)} ` : ''}${mdText(m.name)}${priv}（${mdText(normPath(m.file))}:${m.line}）`);
      for (const route of t.routes) {
        const s = stmt(route.idx);
        const path = impactRouteText(r, route.path, s.fullId, route.via, route.note);
        if (path.includes('→（実装')) multi = true;
        if (route.note) notes.add(route.note);
        lines.push(`  - ${s.type} ${mdCode(s.fullId)}: ${mdText(path)}`);
      }
    }
  }
  const orphans = impactStatementsWithoutCallers(r);
  if (orphans.length) {
    lines.push('', '## 呼び出し元が見つからない文', '');
    for (const s of orphans) lines.push(`- ${s.type} ${mdCode(s.fullId)}（${mdText(normPath(s.file))}:${s.line}）`);
    lines.push('', `※ ${CALLERS_NONE_NOTE}`);
  }
  const tree = impactTreeMarkdown(r);
  if (tree.lines.length) lines.push('', '## 文から呼び出し元へ', '', ...tree.lines);
  if (multi || tree.multi) lines.push('', `※「実装 N 個」は${IMPACT_MULTI_TIP}`);
  for (const n of new Set([...notes, ...tree.notes])) lines.push('', `※「${n}」は${IMPACT_NOTES[n].text}`);
  if (privates || tree.privates) lines.push('', `※ private と書いたメソッドは、${IMPACT_PRIVATE_NOTE}`);
  if (tree.cut) lines.push('', `※「文から呼び出し元へ」は行が多いので、${MAX_MD_TREE_LINES.toLocaleString()} 行で打ち切りました。`);
  if (r.truncated) lines.push('', `※ ${impactLimitNote(r)}`);
  // 経路に入っていない呼び出しがあることは、貼った先で読む人にも伝える
  const gap = gapText('impact', r.gaps);
  if (gap) lines.push('', `※ ${gap}`);
  return lines.join('\n') + '\n';
}

// Markdown に書く「文から呼び出し元へ」の行の数の上限
const MAX_MD_TREE_LINES = 3000;

/**
 * 「文から呼び出し元へ」の木を、Markdown の入れ子のリストにする。画面の木と同じく、文を呼び出しているメソッドから
 * 1 段ずつ呼び出し元をたどる。1 つの文の木で 2 回目に出てきたメソッドは、行は書くが、その呼び出し元は書かない
 */
function impactTreeMarkdown(r) {
  const out = { lines: [], multi: false, privates: false, notes: new Set(), cut: false };
  const push = (depth, text) => {
    if (out.lines.length >= MAX_MD_TREE_LINES) {
      out.cut = true;
      return false;
    }
    out.lines.push(`${'  '.repeat(depth)}- ${text}`);
    return true;
  };
  // path は、このメソッドが呼んでいる側の、文に近いメソッドまで
  // note は、文を呼ぶメソッド（1 段目）がこの文を呼ぶとは限らない理由
  const node = (id, line, depth, path, alternatives, via, done, note) => {
    const m = r.methods[id];
    if (!m) return push(depth, '（上限に来たので、たどっていません）');
    const callers = m.callers || [];
    const marks = [];
    if (note) {
      marks.push(note);
      out.notes.add(note);
    }
    if (alternatives >= 2) {
      marks.push(`実装 ${alternatives} 個`);
      out.multi = true;
    }
    let expand = false;
    if (path.includes(id)) {
      marks.push('くり返し');
    } else if (!callers.length) {
      if (!m.entry && m.private) {
        marks.push('private');
        out.privates = true;
      }
      if (!m.entry) marks.push('呼び出し元なし');
    } else if (done.has(id)) {
      marks.push('呼び出し元は上と同じ');
    } else {
      done.add(id);
      expand = true;
    }
    const text = `${m.entry ? `${mdCode(m.entry.label)} ` : ''}${mdText(m.name)}（${mdText(normPath(m.file))}:${line}）`
      + `${via ? ` → ${mdCode(via)}（resultMap）` : ''}${marks.length ? `（${marks.join('、')}）` : ''}`;
    if (!push(depth, text)) return false;
    if (!expand) return true;
    for (const c of callers) {
      if (!node(c.method, c.line, depth + 1, [...path, id], c.alternatives || 0, '', done)) return false;
    }
    return true;
  };
  for (const s of r.statements) {
    if (!push(0, `${s.type} ${mdCode(s.fullId)}（${mdText(normPath(s.file))}:${s.line}）`)) break;
    const done = new Set();
    let ok = s.callers.length ? true : push(1, '呼び出し元が見つからない');
    for (const c of s.callers) {
      if (c.note) out.notes.add(c.note);
      ok = c.method < 0 ? push(1, `${mdText(normPath(c.file))}:${c.line}（メソッドの外）${c.via ? ` → ${mdCode(c.via)}（resultMap）` : ''}`
        + `${c.note ? `（${c.note}）` : ''}`)
        : node(c.method, c.line, 1, [], 0, c.via || '', done, c.note || '');
      if (!ok) break;
    }
    if (!ok) break;
  }
  return out;
}

// ---------------------------------------------------------------- 条件を組み立てる

/** テーブルと列の候補を取り、入力欄の候補の一覧に入れる */
async function ensureSchema() {
  const generation = ui.generation;
  if (!generation || (ui.schema && ui.schema.generation === generation)) return;
  let r;
  try {
    r = await api('schema');
  } catch (e) {
    return;
  }
  // 候補を読んでいるあいだに読み込み直したときと、ほかのタブで読み込み直したフォルダの候補が返ったときは使わない
  if (generation !== ui.generation || r.generation !== generation) return;
  ui.schema = r;
  $('schema-tables').replaceChildren(...r.tables.map((t) => el('option', { value: t.name })));
}

/** 列の候補を、そのテーブルの列にする。テーブルが空なら、すべての列 */
function fillColumnList(tableName) {
  if (!ui.schema) return;
  const table = (tableName || '').trim().toLowerCase();
  const names = new Set();
  for (const t of ui.schema.tables) {
    const n = t.name.toLowerCase();
    if (!table || n === table || n.endsWith('.' + table)) t.columns.forEach((c) => names.add(c));
  }
  $('schema-columns').replaceChildren(...[...names].sort().slice(0, 3000).map((c) => el('option', { value: c })));
}

/** 検索欄の入力を語に分ける。区切り方は SearchQuery#tokenize と同じで、"..." の中の空白では区切らない */
function splitTerms(q) {
  const terms = [];
  let cur = '';
  let quoted = false;
  for (const c of q) {
    if (c === '"') quoted = !quoted;
    if (/\s/.test(c) && !quoted) {
      if (cur) terms.push(cur);
      cur = '';
    } else {
      cur += c;
    }
  }
  // 閉じていない "（入力の途中）は、無いものとして扱う
  if (quoted) {
    const open = cur.lastIndexOf('"');
    cur = cur.slice(0, open) + cur.slice(open + 1);
  }
  if (cur) terms.push(cur);
  return terms;
}

// 「条件を組み立てる」の句の並び。値はその句の絞り込みの条件の名前（where など）
const CLAUSE_KEYS = ['WHERE', 'JOIN', 'HAVING', 'SELECT', 'GROUP', 'ORDER', 'SET', 'VALUE'].map((k) => CLAUSE_KIND[k]);
const CLAUSE_NAMES = Object.fromEntries(CLAUSES.filter(([, , kind]) => kind)
  .map(([k, label, kind]) => [kind, COLUMN_CLAUSE_NAMES[k] || label]));
const OP_PHRASES = { table: 'を使う', select: 'を読む', insert: 'に行を作る', update: 'を更新する', delete: 'から行を削除する' };

/**
 * テーブルと列のほかの絞り込みの条件（source: など）の、画面の文言。条件の名前の一覧は SYNTAX.otherKinds で、
 * ここには書いた文言だけを使う。values は選んで決める値（値、「条件を組み立てる」の短い名前、説明）、
 * aliases は同じ意味の別の書き方。values の無い条件は、値を入力欄に書く
 */
const OTHER_KINDS = {
  source: {
    label: '文の書き方', multi: true, aliases: { anno: 'annotation', mybatisplus: 'mp' },
    values: [
      ['mybatis', 'MyBatis のすべて', 'MyBatis で実行する文'],
      ['xml', 'mapper XML', 'MyBatis の mapper XML の文'],
      ['annotation', 'アノテーション', 'MyBatis のアノテーションの文'],
      ['provider', 'Provider', 'MyBatis の Provider の文'],
      ['mp', 'MyBatis-Plus', 'MyBatis-Plus が作る文'],
      ['jpa', 'JPA', 'JPA のクエリ'],
      ['datajdbc', 'Spring Data JDBC', 'Spring Data JDBC のリポジトリの文'],
      ['r2dbc', 'Spring Data R2DBC', 'Spring Data R2DBC のリポジトリの文'],
      ['jdbc', 'JDBC', 'JDBC と JdbcTemplate に渡した SQL'],
      ['java', 'Java のすべて', 'Java に書いた文'],
    ],
  },
  parse: { label: '構文解析', values: [['ok', 'できた', '構文解析できた文'], ['ng', 'できなかった', '構文解析できなかった文']] },
  called: { label: '呼び出し元', values: [['yes', '見つかった', '呼び出し元が見つかった文'], ['no', '見つからない', '呼び出し元が見つからない文']] },
  db: { label: 'databaseId', text: 'databaseId', placeholder: '例: mysql。none で databaseId の無い文' },
  file: { label: 'ファイル', text: 'ファイルかフォルダのパス', placeholder: '例: com/example/UserMapper.xml、com/example、*User*' },
};

/** 条件の名前の文言。OTHER_KINDS に無い名前は、名前をそのまま使い、値を入力欄に書く */
function otherKind(kind) {
  return OTHER_KINDS[kind] || { label: kind, text: kind, placeholder: '' };
}

/** 選んで決める値を、別の書き方（anno など）を直した小文字の値にする */
function canonicalValue(k, value) {
  const v = value.toLowerCase();
  return (k.aliases && k.aliases[v]) || v;
}

/**
 * 検索欄の 1 つの語を、「条件を組み立てる」の 1 行の条件にする。
 * 条件でない語（検索語）と、1 行で表せない条件（col:users.id|orders.name など）は、null
 */
function parseCondition(term) {
  const negate = term.startsWith('-') && term.length > 1;
  const t = negate ? term.slice(1) : term;
  const colon = t.indexOf(':');
  if (colon <= 0 || colon === t.length - 1) return null;
  const kind = t.slice(0, colon).toLowerCase();
  const value = t.slice(colon + 1).replace(/^"(.*)"$/, '$1');
  if (!value) return null;
  if (SYNTAX.otherKinds.includes(kind)) return parseOtherCondition(kind, value, negate);
  if (SYNTAX.tableKinds.includes(kind)) return { ...newCondition(), target: 'table', table: value, op: kind, negate };
  let clauses;
  const at = kind.indexOf('@');
  if (at >= 0) {
    // col@cond,order のように、句を指定する条件の名前を並べられる
    if (!SYNTAX.columnKinds.includes(kind.slice(0, at))) return null;
    const parts = kind.slice(at + 1).split(',').map((k) => kindClauses(k.trim()));
    if (parts.some((p) => !p)) return null;
    clauses = [...new Set(parts.flat())];
  } else if (SYNTAX.columnKinds.includes(kind)) {
    clauses = [];
  } else {
    clauses = kindClauses(kind);
    if (!clauses) return null;
  }
  const names = splitTableColumn(value);
  if (!names) return null;
  return { ...newCondition(), target: 'col', ...names, clauses, negate };
}

/**
 * テーブルと列のほかの条件（source: など）を 1 行の条件にする。選んで決める条件で、選べない値か、
 * 1 つしか選べない条件に | で 2 つ以上の値を書いたときは、null
 */
function parseOtherCondition(kind, value, negate) {
  const base = { ...newCondition(), target: 'other', kind, negate };
  const k = otherKind(kind);
  if (!k.values) return { ...base, value };
  const parts = [...new Set(value.split('|').map((v) => v.trim()).filter((v) => v).map((v) => canonicalValue(k, v)))];
  if (parts.length === 0 || parts.some((v) => !k.values.some(([x]) => x === v))) return null;
  if (!k.multi && parts.length > 1) return null;
  return { ...base, value: parts.join('|') };
}

/** 句を指定する列の条件の名前（cond、groupby など）が表す句を、「条件を組み立てる」の句の名前で返す。条件の名前でなければ null */
function kindClauses(kind) {
  const clauses = Object.prototype.hasOwnProperty.call(SYNTAX.clauseKinds, kind) ? SYNTAX.clauseKinds[kind] : null;
  return clauses && clauses.map((k) => CLAUSE_KIND[k]);
}

/** 句の組み合わせを 1 つの名前で書ける条件（where、cond など）の名前。無ければ null */
function clausesKind(ks) {
  for (const kind of Object.keys(SYNTAX.clauseKinds)) {
    const cs = kindClauses(kind);
    if (cs.length === ks.length && ks.every((k) => cs.includes(k))) return kind;
  }
  return null;
}

/**
 * 「テーブル.列」の形の名前で、テーブルと列を分ける「.」の位置。無ければ -1。${...} の中の「.」では分けない
 * （members.${cond.sortColumn} は members と ${cond.sortColumn}）。サーバーの SqlAnalysis.columnDot と同じ決まり
 */
function columnDot(name) {
  let dot = -1;
  let depth = 0;
  for (let i = 0; i < name.length; i++) {
    const c = name[i];
    if ((c === '$' || c === '#') && name[i + 1] === '{') {
      depth++;
      i++;
    } else if (c === '}' && depth > 0) depth--;
    else if (c === '.' && depth === 0) dot = i;
  }
  return dot;
}

/**
 * 列の条件の値を、テーブルの欄と列の欄に分ける。| で区切った値は、
 * テーブルと列のすべての組み合わせ（a.x|a.y|b.x|b.y）のときだけ「a|b」と「x|y」に分けられる。分けられなければ null
 */
function splitTableColumn(value) {
  const parts = value.split('|').map((v) => v.trim()).filter((v) => v);
  if (parts.length === 0) return null;
  if (parts.every((v) => columnDot(v) < 0)) return { table: '', col: parts.join('|') };
  if (!parts.every((v) => columnDot(v) >= 0)) return null;
  const pairs = parts.map((v) => [v.slice(0, columnDot(v)), v.slice(columnDot(v) + 1)]);
  const tables = [...new Set(pairs.map(([t]) => t))];
  const cols = [...new Set(pairs.map(([, c]) => c))];
  const all = new Set(parts);
  if (all.size !== tables.length * cols.length || !tables.every((t) => cols.every((c) => all.has(`${t}.${c}`)))) return null;
  // users. のように列の名前が空のものは、欄に分けると users.*（どれかの列）に変わってしまうので分けない
  if (tables.some((t) => !t) || cols.some((c) => !c) || (cols.length > 1 && cols.includes('*'))) return null;
  return { table: tables.join('|'), col: cols.length === 1 && cols[0] === '*' ? '' : cols.join('|') };
}

/** テーブルの欄と列の欄から、列の条件の値を作る。| で区切ったときは、すべての組み合わせを並べる */
function joinTableColumn(table, col) {
  const split = (v) => v.split('|').map((x) => x.trim()).filter((x) => x);
  const tables = split(table);
  const cols = split(col);
  if (tables.length === 0) return cols.join('|');
  return tables.flatMap((t) => (cols.length ? cols : ['*']).map((c) => `${t}.${c}`)).join('|');
}

/**
 * 1 行の条件を、検索欄に書く語にする。テーブルも列も無ければ null。
 * ただし、テーブルの行で操作を選んだとき（update:*）と、列の行で句を選んだとき（join:*）は、
 * 名前が空欄なら「どれかのテーブル」「どれかの列」の条件にする
 */
function conditionToken(c) {
  const table = c.table.trim();
  let kind;
  let value;
  if (c.target === 'other') {
    kind = c.kind;
    value = c.value.trim();
    if (!value) return null;
  } else if (c.target === 'table') {
    if (!table && c.op === 'table') return null;
    kind = c.op;
    value = table || '*';
  } else {
    value = joinTableColumn(table, c.col) || (c.clauses.length ? '*' : '');
    if (!value) return null;
    const ks = CLAUSE_KEYS.filter((k) => c.clauses.includes(k));
    const col = SYNTAX.columnKinds[0];
    kind = ks.length === 0 ? col : clausesKind(ks) || `${col}@${ks.join(',')}`;
  }
  return `${c.negate ? '-' : ''}${kind}:${/\s/.test(value) ? `"${value}"` : value}`;
}

/** 「条件を組み立てる」の 1 行の条件の説明。filled は条件を書き終えたか（書き終えていなければ、text は入力の案内） */
function conditionText(c) {
  if (c.target === 'other') {
    const token = conditionToken(c);
    if (token) return { text: describeFilter(token), filled: true };
    const k = otherKind(c.kind);
    return { text: k.values ? '当てはまるものを選んでください。' : `${k.text}を入れてください。`, filled: false };
  }
  const desc = describeCondition(c);
  if (!desc) {
    return {
      text: c.target === 'table' ? 'テーブルの名前を入れるか、操作を選んでください。'
        : 'テーブルか列の名前を入れるか、列を書いた句を選んでください。',
      filled: false,
    };
  }
  return { text: c.negate ? `${desc}文を除く` : `${desc}文`, filled: true };
}

/** テーブルか列の 1 行の条件の説明（例: 「users テーブルを更新する」）。条件が無ければ空 */
function describeCondition(c) {
  // users|accounts は「users か accounts」と読む
  // 空欄と「*」は、どれかのテーブルや列
  const any = (v) => v.trim() === '*' ? '' : v.trim();
  // table:users| のように空の選択肢があっても、「users か  テーブル」にしない（サーバーも空の選択肢を読まない）
  const choices = (v) => any(v).split('|').map((x) => x.trim()).filter((x) => x).join(' か ');
  const table = choices(c.table);
  // table:* や col:* のように * と書いたときは、空欄と違って条件を書き終えている
  const star = c.table.trim() === '*' || (c.target === 'col' && c.col.trim() === '*');
  if (c.target === 'table') {
    if (table) return `${table} テーブル${OP_PHRASES[c.op]}`;
    return c.op === 'table' && !star ? '' : `どれかのテーブル${OP_PHRASES[c.op]}`;
  }
  const col = choices(c.col);
  if (!table && !col && !c.clauses.length && !star) return '';
  // ?.email の「?」は、どのテーブルの列かが決まらない列
  const target = table === '?' ? `どのテーブルか決まらない${col ? ` ${col} 列` : '列'}`
    : table ? `${table} テーブルの${col ? ` ${col} 列` : 'どれかの列'}` : col ? `${col} 列` : 'どれかの列';
  const ks = CLAUSE_KEYS.filter((k) => c.clauses.includes(k)).map((k) => CLAUSE_NAMES[k]);
  const where = ks.length === 0 ? '' : ks.length === 1 ? withParticle(ks[0], 'で') : `${ks.join('・')} のどれかで`;
  return `${target}を${/^[A-Za-z]/.test(where) ? ' ' : ''}${where}使う`;
}

/** 読み込んだ文に出てこないテーブルや列を入れたときの知らせ。なければ空 */
function conditionSchemaHint(c) {
  if (!ui.schema || c.target === 'other') return '';
  const tableIn = c.table.trim();
  const colIn = c.target === 'col' ? c.col.trim() : '';
  // ワイルドカードや | を含む名前は、候補と比べない
  if (/[*?|]/.test(tableIn + colIn)) return '';
  const table = tableIn.toLowerCase();
  const tables = ui.schema.tables.filter((t) => {
    const n = t.name.toLowerCase();
    return !table || n === table || n.endsWith('.' + table);
  });
  if (table && tables.length === 0) return `読み込んだ文に、テーブル ${tableIn} は出てきません。`;
  if (colIn && !tables.some((t) => t.columns.some((x) => x.toLowerCase() === colIn.toLowerCase()))) {
    return tableIn ? `読み込んだ文に、テーブル ${tableIn} の列 ${colIn} は出てきません。` : `読み込んだ文に、列 ${colIn} は出てきません。`;
  }
  return '';
}

function newCondition() {
  return { target: 'col', table: '', col: '', clauses: [], op: 'table', kind: SYNTAX.otherKinds[0], value: '', negate: false };
}

/** 条件の行の最初の入力欄にフォーカスを移す */
function focusBuilderRow(li, c) {
  li.querySelector(c.target === 'other' ? '.b-kind' : '.b-table').focus();
}

/** ダイアログを開いたときの検索欄を、組み立てる条件と、そのまま残す語に分ける */
function splitQuery(q) {
  const conditions = [];
  const kept = [];
  for (const term of splitTerms(q)) {
    const c = parseCondition(term);
    if (c) conditions.push(c);
    else kept.push(term);
  }
  return { conditions, kept };
}

function renderBuilderRows() {
  const list = $('b-rows');
  list.replaceChildren(...ui.builder.conditions.map((c, i) => builderRow(c, i)));
  $('b-add-row').disabled = ui.builder.conditions.length >= 10;
}

/** 1 行の条件の入力欄を作る。入力した値は、その行の条件の値に入れる */
function builderRow(c, i) {
  const li = $('b-row-template').content.firstElementChild.cloneNode(true);
  const q = (sel) => li.querySelector(sel);
  q('.b-num').textContent = `条件 ${i + 1}`;
  for (const b of li.querySelectorAll('.b-target button')) {
    b.setAttribute('aria-checked', String(b.dataset.target === c.target));
    b.addEventListener('click', () => {
      c.target = b.dataset.target;
      renderBuilderRows();
      updateBuilder();
      focusBuilderRow($('b-rows').children[i], c);
    });
  }
  q('.b-grid').hidden = c.target === 'other';
  q('.b-other').hidden = c.target !== 'other';
  q('.b-values').hidden = true;
  q('.b-text-field').hidden = true;
  if (c.target === 'other') fillOtherFields(li, c, i);
  q('.b-col-field').hidden = c.target !== 'col';
  q('.b-clauses').hidden = c.target !== 'col';
  q('.b-ops').hidden = c.target !== 'table';
  q('.b-table').value = c.table;
  q('.b-col').value = c.col;
  q('.b-negate').checked = c.negate;
  q('.b-table').addEventListener('input', (e) => { c.table = e.target.value; updateBuilder(); });
  q('.b-col').addEventListener('input', (e) => { c.col = e.target.value; updateBuilder(); });
  // 列の候補を、この行のテーブルの列にする
  q('.b-col').addEventListener('focus', () => fillColumnList(c.table));
  q('.b-negate').addEventListener('change', (e) => { c.negate = e.target.checked; updateBuilder(); });
  for (const box of li.querySelectorAll('.b-clauses input')) {
    box.checked = c.clauses.includes(box.value);
    box.addEventListener('change', () => {
      c.clauses = [...li.querySelectorAll('.b-clauses input:checked')].map((x) => x.value);
      updateBuilder();
    });
  }
  for (const r of li.querySelectorAll('.b-ops input')) {
    r.name = `b-op-${i}`;
    r.checked = r.value === c.op;
    r.addEventListener('change', () => { c.op = r.value; updateBuilder(); });
  }
  q('.b-remove').addEventListener('click', () => {
    ui.builder.conditions.splice(i, 1);
    if (ui.builder.conditions.length === 0) ui.builder.conditions.push(newCondition());
    renderBuilderRows();
    updateBuilder();
  });
  return li;
}

/**
 * 「そのほか」の行の、条件の種類と値の入力欄を作る。値を選んで決める条件（source: など）は値を並べ、
 * そのほか（db: と file:）は入力欄に書く。種類を変えると値を空にする
 */
function fillOtherFields(li, c, i) {
  const q = (sel) => li.querySelector(sel);
  const kindSelect = q('.b-kind');
  kindSelect.replaceChildren(...SYNTAX.otherKinds.map((kind) =>
    el('option', { value: kind, text: `${otherKind(kind).label}（${kind}:）` })));
  kindSelect.value = c.kind;
  kindSelect.addEventListener('change', () => {
    c.kind = kindSelect.value;
    c.value = '';
    renderBuilderRows();
    updateBuilder();
    focusBuilderRow($('b-rows').children[i], c);
  });
  const k = otherKind(c.kind);
  if (!k.values) {
    q('.b-text-field').hidden = false;
    q('.b-text-label').textContent = k.text;
    q('.b-text').placeholder = k.placeholder;
    q('.b-text').value = c.value;
    q('.b-text').addEventListener('input', (e) => { c.value = e.target.value; updateBuilder(); });
    return;
  }
  const chosen = c.value.split('|');
  const box = q('.b-values');
  box.hidden = false;
  box.replaceChildren(el('span', { class: 'b-set-label', text: k.multi ? 'どれか（2 つ以上選べる）' : '値' }),
    ...k.values.map(([value, label, desc]) => {
      const input = el('input', { type: k.multi ? 'checkbox' : 'radio', name: `b-val-${i}`, value });
      input.checked = chosen.includes(value);
      input.addEventListener('change', () => {
        c.value = [...box.querySelectorAll('input:checked')].map((x) => x.value).join('|');
        updateBuilder();
      });
      return el('label', { class: 'check', title: desc }, input, label);
    }));
}

/** 組み立てた条件から、検索欄に入れる文字列を作る */
function builderQuery() {
  const tokens = ui.builder.conditions.map(conditionToken).filter((t) => t);
  return [...ui.builder.kept, ...new Set(tokens)].join(' ');
}

let builderCountTimer = null;
let builderCountSeq = 0;

function updateBuilder() {
  const rows = $('b-rows').children;
  ui.builder.conditions.forEach((c, i) => {
    const li = rows[i];
    if (!li) return;
    const { text, filled } = conditionText(c);
    li.querySelector('.b-desc').textContent = text;
    li.querySelector('.b-row-result').classList.toggle('empty-cond', !filled);
    li.querySelector('.b-row-hint').textContent = filled ? conditionSchemaHint(c) : '';
    li.querySelector('.b-row-count').textContent = '';
  });
  const kept = ui.builder.kept;
  $('b-keep').textContent = kept.length ? `検索欄の ${kept.join(' ')} はそのまま残し、合わせて探します。` : '';
  const q = builderQuery();
  $('b-out').textContent = q || '（空）';
  clearTimeout(builderCountTimer);
  const seq = ++builderCountSeq;
  if (!ui.generation) {
    $('b-count').textContent = '';
    return;
  }
  $('b-count').textContent = '当てはまる文を数えています…';
  builderCountTimer = setTimeout(() => countBuilder(seq), 250);
}

/** 条件ごとの文の数と、すべての条件に合う文の数を表示する */
async function countBuilder(seq) {
  const base = { ...searchParams(), mode: currentMode() === 'regex' ? 'all' : currentMode(), limit: 0 };
  const conditions = ui.builder.conditions;
  try {
    const each = await Promise.all(conditions.map((c) => {
      const token = conditionToken(c);
      return token ? api('search', { ...base, q: token }) : null;
    }));
    const q = builderQuery();
    const all = await api('search', { ...base, q });
    if (seq !== builderCountSeq) return;
    const rows = $('b-rows').children;
    each.forEach((r, i) => {
      if (!r || r.error || !rows[i]) return;
      rows[i].querySelector('.b-row-count').textContent = conditions[i].negate ? `（除いた残り ${r.total} 件）` : `（${r.total} 件）`;
      rows[i].querySelector('.b-row-count').classList.toggle('zero', r.total === 0);
    });
    if (all.error) {
      $('b-count').textContent = all.error;
      $('b-count').classList.add('zero');
      return;
    }
    const filled = conditions.filter((c) => conditionToken(c)).length;
    const label = !q ? 'すべての文' : filled > 1 || ui.builder.kept.length ? 'すべての条件に合う文' : '条件に合う文';
    // 行ごとの件数も合わせた件数も、検索欄の下で選んだ文の種類と書き方の絞り込みを含めて数える
    const off = excludedText();
    $('b-count').textContent = `${label}: ${all.total} 件`
      + (off ? `（行ごとの件数も、${off} を除いて数えています）` : '');
    $('b-count').classList.toggle('zero', all.total === 0);
  } catch (e) {
    // 正規表現の検索を時間の上限で打ち切ったときは、そのことを件数の代わりに出す
    if (seq === builderCountSeq) {
      $('b-count').textContent = e.status === 422 ? e.message : '';
      $('b-count').classList.toggle('zero', e.status === 422);
    }
  }
}

function openBuilder() {
  const { conditions, kept } = splitQuery($('q').value);
  ui.builder = { conditions: conditions.length ? conditions : [newCondition()], kept };
  renderBuilderRows();
  updateBuilder();
  ensureSchema().then(updateBuilder);
  if (!$('builder-dialog').open) $('builder-dialog').showModal();
  const rows = $('b-rows').children;
  focusBuilderRow(rows[rows.length - 1], ui.builder.conditions[rows.length - 1]);
}

function addBuilderRow() {
  ui.builder.conditions.push(newCondition());
  renderBuilderRows();
  updateBuilder();
  const rows = $('b-rows').children;
  rows[rows.length - 1].scrollIntoView({ block: 'nearest' });
  focusBuilderRow(rows[rows.length - 1], ui.builder.conditions[rows.length - 1]);
}

function applyBuilder() {
  $('q').value = builderQuery();
  if (currentMode() === 'regex') {
    setMode('all');
    toast('絞り込みの条件は正規表現の検索では使えないので、「すべての語」に切り替えました');
  }
  setListView('statements');
  runSearch();
}

// ---------------------------------------------------------------- 検索欄の下の、絞り込みの条件の一覧

/** 検索欄にある絞り込みの条件を、検索欄の下に読める形で並べる。× で、その条件を検索欄から消す */
function renderActiveFilters() {
  const box = $('active-filters');
  // 正規表現の検索では、入力の全体を正規表現として扱い、絞り込みの条件にはならない
  const terms = currentMode() === 'regex' ? [] : splitTerms($('q').value);
  const chips = [];
  terms.forEach((term, i) => {
    const c = parseCondition(term);
    let text;
    if (c) {
      text = conditionText(c).text;
    } else if (isFilterTerm(term)) {
      text = describeFilter(term);
    } else {
      return;
    }
    chips.push(el('span', { class: 'fchip' + (c && c.negate ? ' neg' : ''), title: term },
      el('button', { type: 'button', class: 'fchip-text', text, title: `${term}\nクリックすると「条件を組み立てる」で直せます`, onclick: openBuilder }),
      el('button', {
        type: 'button', class: 'fchip-x', 'aria-label': `${text} を消す`, title: 'この条件を消す', text: '×',
        onclick: () => {
          const rest = splitTerms($('q').value);
          // 説明を作ったあとに検索欄を書き換えていたら、同じ語を探して消す
          const at = rest[i] === term ? i : rest.indexOf(term);
          if (at >= 0) rest.splice(at, 1);
          $('q').value = rest.join(' ');
          runSearch();
        },
      })));
  });
  box.hidden = chips.length === 0;
  if (chips.length === 0) {
    box.replaceChildren();
    return;
  }
  box.replaceChildren(el('span', { class: 'opt-label', text: chips.length > 1 ? 'すべてに合う文' : '絞り込み' }), ...chips);
}

/** テーブルと列の条件のほかの絞り込みの条件（source: など）の説明。説明できなければ、書いたままの語 */
function describeFilter(term) {
  const negate = term.startsWith('-');
  const t = negate ? term.slice(1) : term;
  const colon = t.indexOf(':');
  const kind = t.slice(0, colon).toLowerCase();
  const value = t.slice(colon + 1).replace(/^"(.*)"$/, '$1');
  // | で区切った値は、値ごとの説明を「か、」でつなぐ
  const parts = value.split('|').map((x) => x.trim()).filter((x) => x);
  const k = OTHER_KINDS[kind];
  let texts;
  if (k && k.values) {
    texts = parts.map((p) => {
      const found = k.values.find(([x]) => x === canonicalValue(k, p));
      return found && found[2];
    });
  } else if (kind === 'db') {
    texts = parts.map((p) => (p.toLowerCase() === 'none' ? 'databaseId の無い文' : `databaseId が ${p} の文`));
  } else if (kind === 'file') {
    texts = parts.map((p) => `${p} のファイルの文`);
  }
  if (!texts || texts.length === 0 || texts.some((x) => !x)) return term;
  const text = texts.join('か、');
  return negate ? `${text}を除く` : text;
}

/** 絞り込みの条件（table: や source: など）の語か */
function isFilterTerm(term) {
  const t = term.startsWith('-') ? term.slice(1) : term;
  const colon = t.indexOf(':');
  if (colon <= 0 || colon === t.length - 1) return false;
  const kind = t.slice(0, colon).toLowerCase();
  const at = kind.indexOf('@');
  // col@foo: のように句の名前でないものを書いた語は、サーバーも条件にせず文字として探す
  return at >= 0 ? SYNTAX.columnKinds.includes(kind.slice(0, at))
    && kind.slice(at + 1).split(',').every((c) => Object.prototype.hasOwnProperty.call(SYNTAX.clauseKinds, c.trim()))
    : FILTER_KINDS.has(kind);
}

function renderResults(r) {
  const list = $('results');
  // サーバーが並べ替えの指定（sort）どおりに並べてから上限で切って返す
  const hits = ui.hits;
  if (hits.length === 0) {
    $('results-empty').replaceChildren(noHitsHelp());
  }
  $('result-summary').replaceChildren(el('b', { text: r.total }),
    r.total === r.all ? ' 件' : ` / ${r.all} 件`);
  ui.searchGaps = r.gaps;
  ui.searchProblems = r.problems || [];
  renderResultsGap();
  setStatus($('q').value.trim() ? `「${$('q').value.trim()}」に一致する文: ${r.total} 件` : `すべての文: ${r.total} 件`);

  const items = [];
  const groups = resultGroups(hits);
  groups.forEach((g, i) => {
    items.push(groupHeader(g, r.truncated && i === groups.length - 1));
    items.push(...g.hits.map((h) => resultRow(h, g)));
  });
  if (r.truncated) {
    items.push(el('li', { class: 'more', text: `ほかに ${r.total - hits.length} 件あります。検索語を足して絞り込むか、ファイルに出力してください。` }));
  }
  list.replaceChildren(...items);
  setListView(ui.listView);
  loadDeepValues();

  const stillThere = hits.some((h) => h.idx === ui.selectedIdx);
  if (stillThere) {
    loadDetail(ui.selectedIdx); // 検索語が変わったので、色を付け直す
    scrollSelectedIntoView();
  } else if (hits.length > 0) {
    select(hits[0].idx, false, false);
  } else {
    ui.selectedIdx = null;
    showDetail(null);
  }
}

/**
 * 一覧の文を、並び順に合わせて見出しでまとめる（ファイルの順ならファイル、namespace.id の順なら namespace、種類の順なら種類）。
 * サーバーが並べた順は変えず、続いている文をまとめる。source は、まとめた文の書き方がすべて同じなら、その文の 1 つ
 */
function resultGroups(hits) {
  const by = $('sort').value;
  const keyOf = (h) => (by === 'type' ? h.type : by === 'id' ? h.namespace : h.file);
  const groups = [];
  for (const h of hits) {
    const last = groups[groups.length - 1];
    if (last && last.key === keyOf(h)) last.hits.push(h);
    else groups.push({ by, key: keyOf(h), hits: [h] });
  }
  for (const g of groups) {
    g.source = by !== 'type' && g.hits.every((h) => h.source === g.hits[0].source) ? g.hits[0] : null;
  }
  return groups;
}

/** まとめた文の見出し。cut なら、一覧の件数の上限で続きを出していない */
function groupHeader(g, cut) {
  const count = el('span', { class: 'group-count', text: g.hits.length + (cut ? '+' : '') });
  if (g.by === 'type') {
    return el('li', { class: 'group' }, el('span', { class: 'badge t-' + g.key, text: g.key }), el('span', { class: 'spacer' }), count);
  }
  const tag = g.source ? setSourceTag(el('span'), g.source) : null;
  if (g.by === 'id') {
    const dot = g.key.lastIndexOf('.');
    return el('li', { class: 'group' },
      el('span', { class: 'group-name mono', text: g.key.slice(dot + 1) || '（namespace なし）' }),
      el('span', { class: 'group-dir', text: dot > 0 ? g.key.slice(0, dot) : '' }), tag, count);
  }
  const path = normPath(g.key);
  const slash = path.lastIndexOf('/');
  const name = path.slice(slash + 1);
  const ext = name.slice(name.lastIndexOf('.') + 1).toLowerCase();
  return el('li', { class: 'group', act: { kind: 'file', path, sql: true } },
    el('span', { class: 'ft-icon ft-' + ext, text: FILE_ICON[ext] || ext.slice(0, 1).toUpperCase() }),
    el('button', {
      type: 'button', class: 'group-name', text: name, title: `${path}\nファイル全体を表示`,
      act: { kind: 'file', path, sql: true, click: 'show' }, onclick: () => showFile(path),
    }),
    el('span', { class: 'group-dir', title: path, text: slash > 0 ? path.slice(0, slash) : '' }),
    tag,
    iconButton('funnel', 'このファイルの文に絞り込む', () => addFilter('file', path)),
    count);
}

/** 一覧の 1 行。見出し（g）に書いてあることは、行では繰り返さない */
function resultRow(h, g) {
  const snippet = el('div', { class: 'snippet' });
  appendHighlighted(snippet, h.snippet, h.ranges);
  const full = (h.namespace ? h.namespace + '.' : '') + h.id;
  const shortNs = h.namespace ? h.namespace.slice(h.namespace.lastIndexOf('.') + 1) : '';
  const fileName = h.file.split(/[\\/]/).pop();
  const nsShown = g.by === 'id' || (g.by === 'file' && shortNs === fileName.replace(/\.[^.]*$/, ''));
  const act = { kind: 'statement', idx: h.idx, fullId: full, path: h.file, click: 'show', inList: true };
  return el('li', {
    'data-idx': h.idx, class: h.idx === ui.selectedIdx ? 'selected' : '', onclick: () => select(h.idx), act,
  },
    el('span', { class: 'badge t-' + h.type, text: h.type }),
    el('div', { class: 'r1' },
      el('span', { class: 'rid', title: full },
        el('b', { text: h.id }),
        shortNs && !nsShown ? el('span', { class: 'ns', text: shortNs }) : null),
      el('span', { class: 'loc', title: h.file + ':' + h.line, text: (g.by === 'file' ? '' : fileName) + ':' + h.line })),
    snippet,
    resultTags(h, !g.source),
    varTags(h),
    el('span', { class: 'row-actions' },
      iconButton('open', 'ファイルを開く', () => openInEditor({ idx: h.idx }), { tabindex: '-1' }),
      iconButton('more', 'この文の操作', (e) => openMenuUnder(e.currentTarget, act), { tabindex: '-1' })));
}

const FILTER_KINDS = new Set([...SYNTAX.tableKinds, ...SYNTAX.columnKinds, ...SYNTAX.otherKinds,
  ...Object.keys(SYNTAX.clauseKinds)]);

/**
 * 検索欄の入力のうち、含むことを求める検索語（- で始まる語と、絞り込みの条件を除く）。
 * 区切り方は SearchQuery#tokenize と同じで、"..." の中の空白では区切らない
 */
function includeTerms(q) {
  return splitTerms(q).filter((t) => {
    if (t.startsWith('-') && t.length > 1) return false;
    if (isFilterTerm(t)) return false;
    return t.replace(/^"|"$/g, '').trim() !== '';
  });
}

/** 一致する文が無いときの表示。絞り込みを緩める操作があれば、その操作のボタンも出す */
function noHitsHelp() {
  const box = el('div', {}, el('h3', { text: '条件に一致する文はありません' }));
  const off = excludedText();
  if (off) {
    box.append(el('p', {}, `${off} を除いて探しています。`,
      el('button', {
        type: 'button', class: 'linkish', text: '除かずに探す',
        onclick: () => { document.querySelectorAll('.options .chip').forEach((c) => setChip(c, true)); runSearch(); },
      })));
  }
  const terms = includeTerms($('q').value);
  if (currentMode() === 'all' && terms.length > 1) {
    box.append(el('p', {}, '空白で区切った語をすべて含む文を探しています。',
      el('button', {
        type: 'button', class: 'linkish', text: 'どれかの語を含む文を探す',
        onclick: () => { setMode('any'); runSearch(); },
      })));
  }
  const on = [['opt-word', '「単語単位」'], ['opt-case', '「大文字・小文字を区別」']]
    .filter(([id]) => $(id).checked).map(([, label]) => label);
  if (on.length) {
    box.append(el('p', {}, `${on.join('と')}をオンにしています。`,
      el('button', {
        type: 'button', class: 'linkish', text: 'オフにして探す',
        onclick: () => { $('opt-word').checked = false; $('opt-case').checked = false; runSearch(); },
      })));
  }
  return box;
}

/** 文の書き方（MyBatis の XML、JPA など）の札。押すと、同じ書き方の文に絞り込む */
function setSourceTag(tag, d) {
  const filter = () => addFilter('source', d.sourceKey);
  tag.textContent = d.sourceLabel;
  tag.className = 'tag src src-' + d.source;
  tag.setAttribute('role', 'button');
  tag.tabIndex = 0;
  tag.title = `${d.sourceLabel} の文です。\n押すと、${describeFilter('source:' + d.sourceKey)}に絞り込みます（source:${d.sourceKey}）。`;
  tag.onclick = (e) => { e.stopPropagation(); filter(); };
  tag.onkeydown = (e) => { if (e.key === 'Enter') { e.preventDefault(); e.stopPropagation(); filter(); } };
  return tag;
}

// 一覧の行に出すテーブルの数の上限。残りは「＋12」のボタンにまとめる
const MAX_ROW_TABLES = 8;

/** 一覧の行の、databaseId、テーブルと操作の札。文の書き方は、見出しに出していなければ（withSource）ここに出す */
function resultTags(h, withSource) {
  const row = el('div', { class: 'r3' });
  if (withSource) row.append(setSourceTag(el('span'), h));
  if (h.databaseId) row.append(el('span', { class: 'tag db', text: h.databaseId, title: 'databaseId' }));
  if (h.heuristic) {
    row.append(el('span', { class: 'tag guess', text: '推定', title: '構文解析できなかったので、テーブルを FROM などの直後の名前から推定しています' }));
  }
  row.append(...withMore(h.tables.map(tableChip), MAX_ROW_TABLES));
  return row.childNodes.length ? row : null;
}

/** 一覧の行の、${...} に入る値の札の行。札が多くても読めるように、折り返して並べる */
function varTags(h) {
  if (!h.vars || !h.vars.length) return null;
  const tracing = h.vars.some((v) => v.trace && !v.deep);
  return el('div', { class: 'r4' }, ...h.vars.map((v) => varTag(h.idx, v)),
    tracing ? el('span', {
      class: 'var-pending', text: 'さかのぼり中…',
      'data-tip': '引数をそのまま渡している呼び出し元があるので、その呼び出し元をさかのぼって値を探しています。',
    }) : null);
}

let deepSeq = 0;

/**
 * 一覧の行の ${...} のうち、引数をそのまま渡している呼び出し元があるものは、呼び出し元をさかのぼった値を
 * サーバーに聞き、札を差し替える。サーバーが呼び出しの木を作り終えるまで、少し待って聞き直す
 */
async function loadDeepValues() {
  const seq = ++deepSeq;
  const idxs = ui.hits.filter((h) => h.vars && h.vars.some((v) => v.trace && !v.deep)).map((h) => h.idx);
  if (!idxs.length || (ui.appState && ui.appState.traceVariables === false)) return;
  for (let i = 0; i < 300; i++) {
    let r;
    try {
      r = await api('varvalues', { gen: ui.generation, idxs: idxs.join(',') });
    } catch (e) {
      // 「さかのぼり中」のまま残さない
      if (seq === deepSeq) applyDeepValues({}, true);
      return;
    }
    if (seq !== deepSeq) return;
    if (!r.pending) {
      applyDeepValues(r.vars, !!(r.off || r.failed));
      return;
    }
    await new Promise((ok) => setTimeout(ok, 1000));
    if (seq !== deepSeq) return;
  }
  applyDeepValues({}, true);
}

/** stop は、さかのぼるのをやめたとき（設定でやめたときや、呼び出しの木を作れなかったとき） */
function applyDeepValues(vars, stop) {
  for (const h of ui.hits) {
    if (stop && h.vars) {
      // 「さかのぼり中」を消す
      h.vars = h.vars.map((v) => ({ ...v, trace: false }));
    } else if (vars[h.idx]) {
      h.vars = vars[h.idx];
    } else {
      continue;
    }
    const li = $('results').querySelector(`li[data-idx="${h.idx}"]`);
    const old = li && li.querySelector('.r4');
    if (old) old.replaceWith(varTags(h));
    if (h.idx === ui.selectedIdx && ui.detail) renderVariableHeads(h.vars);
  }
}

// ---------------------------------------------------------------- ${...} の値

/** ${...} に入る値。空の文字列は、見えるように書く */
function varValueText(x) {
  return x === '' ? '（空）' : x;
}

/** 一覧の行に出す、${...} に入る値の札。押すと、詳細の欄でその変数の値を表示する */
function varTag(idx, v) {
  const shown = v.values.slice(0, 3).map(varValueText).join(' | ')
    + (v.values.length > 3 ? ` ほか ${v.values.length - 3} 個` : '');
  const text = '${' + v.name + '} = ' + (v.values.length ? shown + (v.open ? ' ／ 不明あり' : '') : '不明');
  const tip = (v.values.length
    ? (v.open
      ? '呼び出し元が渡す定数の値です。ソースから値が決まらない呼び出し元もあります。'
      : '呼び出し元が渡す値です。見つけた呼び出し元はどれも定数を渡しています。')
    : 'ソースから値が決まりません。')
    + (v.upValues && v.upValues.length ? `
呼び出し元をさかのぼって見つけた値: ${v.upValues.map(varValueText).join(' | ')}` : '');
  const go = (e) => { e.stopPropagation(); revealVariable(idx, v.name); };
  return el('span', {
    class: 'tag var' + (v.values.length ? '' : ' open'), role: 'button', tabindex: '0', text,
    'data-tip': `${tip}\n押すと、詳細の欄の「\${...} の値」で、呼び出し元ごとの値を表示します。`,
    act: { kind: 'var', idx, name: v.name, values: v.values, click: 'show' },
    onclick: go,
    // ほかの札と同じく、キーボードの Enter でも押せるようにする
    onkeydown: (e) => { if (e.key === 'Enter') { e.preventDefault(); go(e); } },
  });
}

/** 詳細の欄で、文の ${...} の値の節を表示する */
function revealVariable(idx, name) {
  closeViewer();
  switchPane('sql');
  if (ui.selectedIdx !== idx || !ui.detail) {
    ui.pendingVar = name;
    select(idx);
    return;
  }
  showSide('detail');
  scrollToVariable(name);
}

function scrollToVariable(name) {
  const box = $('d-vars');
  if (!box) return;
  box.open = true;
  const row = [...box.querySelectorAll('.var')].find((x) => x.dataset.var === name) || box;
  row.scrollIntoView({ block: 'nearest' });
  row.classList.remove('flash');
  void row.offsetWidth;
  row.classList.add('flash');
}

const VAR_KIND_LABEL = { CONSTANT: '定数', PARAMETER: '引数', UNKNOWN: '不明' };

/** 詳細の「${...} の値」。変数ごとに、呼び出し元が渡している値を並べる */
function renderVariables(d) {
  if (!d.variables || !d.variables.length) return null;
  return el('details', { class: 'cols vars', id: 'd-vars', open: '' },
    el('summary', {
      text: `\${...} の値（${d.variables.length}）`,
      'data-tip': 'SQL に残った ${...} に、呼び出し元がどの値を渡しているかです。文字列や final の定数を渡していれば、その値を表示します。'
        + 'Map や Entity を渡しているときは、mapper を呼ぶメソッドの中で put や setter で入れた値を表示します。'
        + 'メソッドの戻り値や、ほかのメソッドに渡した Map や Entity の中の値は、値をたどりません。',
    }),
    el('div', { class: 'var-list' }, ...d.variables.map(renderVariable)));
}

function renderVariable(v) {
  const values = [...new Set(v.sites.flatMap((s) => s.values))];
  const head = el('div', { class: 'var-head' },
    el('code', { class: 'var-name', text: '${' + v.name + '}' }),
    v.param ? el('span', { class: 'muted', text: `← 引数 ${v.param}` }) : null,
    el('span', { class: 'var-values' }, ...varValueChips(values, [])));
  // 一覧で呼び出し元をさかのぼった値を聞いてあれば、それも並べる
  const hit = ui.hits.find((h) => h.idx === ui.selectedIdx);
  const summary = hit && hit.vars && hit.vars.find((x) => x.name === v.name && x.deep);
  if (summary) head.querySelector('.var-values').replaceChildren(...varValueChips(summary.values, summary.upValues));
  return el('div', { class: 'var', 'data-var': v.name },
    head,
    v.note ? el('div', { class: 'var-note', text: v.note }) : null,
    v.sites.length ? el('ul', { class: 'var-sites' }, ...v.sites.map((s) => renderVarSite(s, []))) : null);
}

/** 変数の値の札。up は、呼び出し元をさかのぼって見つけた値 */
function varValueChips(values, up) {
  return values.map((x) => el('code', {
    class: 'var-value' + (up.includes(x) ? ' up' : ''), text: varValueText(x),
    ...(up.includes(x) ? { 'data-tip': '呼び出し元をさかのぼって見つけた値です。' } : {}),
  }));
}

/** 一覧でさかのぼった値が届いたら、詳細の欄の変数の見出しの値を差し替える */
function renderVariableHeads(vars) {
  for (const row of document.querySelectorAll('#d-vars .var')) {
    const v = vars.find((x) => x.name === row.dataset.var && x.deep);
    const box = row.querySelector('.var-values');
    if (v && box) box.replaceChildren(...varValueChips(v.values, v.upValues));
  }
}

/**
 * 1 つの呼び出し元で渡している値の行。押すとソースのタブでその行を表示する。
 * 呼び出し元のメソッドの引数をそのまま渡していれば、そのメソッドの呼び出し元をさかのぼるボタンを出す。
 * chain は、さかのぼってきた引数（「パス:行:引数」）の並び。同じ所に戻ったら、それ以上さかのぼらない
 */
function renderVarSite(s, chain) {
  const go = () => showSource({ path: s.path, line: s.line });
  const li = el('li', {
    class: 'var-site k-' + s.kind, role: 'button', tabindex: '0',
    title: `${s.path}:${s.line}\nクリックすると、このファイルのこの行を表示します`,
    act: { kind: 'site', path: s.path, line: s.line, site: s, chain, click: 'show' },
    onkeydown: (e) => { if (e.key === 'Enter' && e.target === li) { e.preventDefault(); go(); } },
  });
  li.addEventListener('click', (e) => { if (!e.target.closest('button') && !e.target.closest('.var-up')) go(); });
  const what = [el('span', { class: 'var-kind', text: VAR_KIND_LABEL[s.kind] })];
  if (s.kind === 'CONSTANT') {
    what.push(...s.values.map((x) => el('code', { class: 'var-value', text: varValueText(x) })));
    if (s.originPath) {
      what.push(el('button', {
        type: 'button', class: 'linkish var-origin', text: `定義 ${s.originPath.split('/').pop()}:${s.originLine}`,
        'data-tip': `${s.originPath}:${s.originLine}\n押すと、値を書いた所を表示します。`,
        onclick: () => showSource({ path: s.originPath, line: s.originLine }),
      }));
    }
  } else if (s.kind === 'PARAMETER') {
    // 引数を途中で入れ直していれば、入れ直す値も並べる
    what.push(el('span', { class: 'var-why', text: s.values.length ? `${s.method} の引数 ${s.detail} か、次の値を渡しています。`
      : `${s.method} の引数 ${s.detail} をそのまま渡しています。` }),
      ...s.values.map((x) => el('code', { class: 'var-value', text: varValueText(x) })));
  } else {
    what.push(el('span', { class: 'var-why', text: s.detail }));
  }
  li.append(
    el('div', { class: 'var-r1' },
      el('span', { class: 'where mono', text: `${s.path.split('/').pop()}:${s.line}` }),
      el('span', { class: 'method', text: s.method }),
      s.alternatives ? impactMultiBadge(s.alternatives) : null,
      s.expr ? el('code', { class: 'call', text: s.expr }) : null),
    el('div', { class: 'var-r2' }, ...what));
  if (s.kind === 'PARAMETER') {
    const key = `${s.path}:${s.line}:${s.detail}`;
    if (chain.includes(key)) {
      li.append(el('div', { class: 'var-why', text: 'さかのぼってきた呼び出しに戻りました。ここでさかのぼるのをやめます。' }));
    } else {
      const btn = el('button', {
        type: 'button', class: 'small var-up-btn', text: '呼び出し元をさかのぼる',
        'data-tip': `${s.method} を呼んでいる所で、引数 ${s.detail} に渡している値を表示します。`,
        onclick: () => traceUp(li, s, [...chain, key], btn),
      });
      li.querySelector('.var-r2').append(btn);
    }
  }
  return li;
}

/** 引数をそのまま渡している呼び出し元から、1 段さかのぼる。もう一度押すと閉じる */
async function traceUp(li, s, chain, btn) {
  const shown = li.querySelector(':scope > .var-up');
  if (shown) {
    shown.remove();
    btn.textContent = '呼び出し元をさかのぼる';
    return;
  }
  btn.disabled = true;
  btn.textContent = 'さかのぼっています…';
  let r;
  try {
    r = await api('trace', { gen: ui.generation, path: s.path, line: s.line, param: s.detail }, 'GET',
      () => li.isConnected);
  } catch (e) {
    if (e.cancelled) return;
    btn.disabled = false;
    btn.textContent = '呼び出し元をさかのぼる';
    toast(e.message, true);
    return;
  }
  btn.disabled = false;
  btn.textContent = 'さかのぼるのをやめる';
  const box = el('div', { class: 'var-up' });
  // 自分自身を呼ぶ所（再帰）しか無いときも、外の呼び出し元は見つかっていない
  if (r.sites.every((x) => x.recursive)) {
    const entry = r.method.entry;
    box.append(el('div', {
      class: 'var-why',
      text: `${r.method.name} の呼び出し元は見つかりません。`
        + (entry ? `このメソッドは${withParticle(entry.kindLabel, 'の')}入口（${entry.label}）です。` : ''),
    }));
  }
  if (r.sites.length) {
    box.append(el('ul', { class: 'var-sites' }, ...r.sites.map((x) => renderVarSite(x, chain))));
  }
  li.append(box);
}

function renderEmpty() {
  $('search-hint').hidden = true;
  $('results').replaceChildren();
  $('results').hidden = true;
  $('results-gap').hidden = true;
  $('result-summary').textContent = '';
  const recent = (ui.appState && ui.appState.recentFolders) || [];
  const box = el('div', {},
    el('h3', { text: 'はじめに' }),
    el('ol', {},
      el('li', { text: '上の欄に、プロジェクトのフォルダのパスを入れるか、「参照…」で選ぶ' }),
      el('li', { text: '「読み込み」を押す。フォルダの下にある MyBatis の mapper XML と mapper の Java のソースに加えて、MyBatis-Plus、Spring Data JPA と JDBC、JdbcTemplate で実行する SQL も読み込む' }),
      el('li', { text: '検索欄に SQL の語を入れる。「テーブル（CRUD）」でテーブルごとの操作の数を、「列の使われ方」で列を WHERE や JOIN などのどこで使うかを見られる' }),
      el('li', { text: '一覧で文を選ぶと、詳細の欄に SQL と呼び出し元を表示する。「影響範囲」では一致した文から API などの入口まで、「呼び出しの流れ」では選んだ文の呼び出し元のコードをさかのぼれる' })));
  if (recent.length) {
    box.append(el('h3', { text: '最近読み込んだフォルダ' }),
      el('ul', { class: 'recent-list' }, ...recent.map((f) =>
        el('li', {}, el('button', { type: 'button', title: f, onclick: () => { $('folder').value = f; startLoad(f); } },
          el('span', { class: 'recent-name', text: folderName(f) }),
          el('span', { class: 'recent-parent', text: f }))))));
  }
  $('results-empty').replaceChildren(box);
  $('results-empty').hidden = false;
  $('crud').hidden = true;
  $('colview').hidden = true;
  $('impact').hidden = true;
  showDetail(null);
}

/**
 * 文を選んで、詳細の欄に表示する。toSql なら「SQL」のタブに切り替える。
 * toSql でなく「呼び出しの流れ」のタブを開いているときは、そのタブのまま、選んだ文に合わせて表示し直す。
 * 一覧と詳細を 1 つずつ表示しているときは、詳細に切り替える。reveal が false なら一覧のままにする
 */
function select(idx, toSql = false, reveal = true) {
  ui.selectedIdx = idx;
  if (reveal) showSide('detail');
  switchPane(ui.pane === 'flow' && !toSql ? 'flow' : 'sql');
  for (const li of $('results').children) {
    li.classList.toggle('selected', Number(li.dataset.idx) === idx);
  }
  scrollSelectedIntoView();
  loadDetail(idx);
}

function scrollSelectedIntoView() {
  const li = $('results').querySelector('li.selected');
  if (!li) return;
  const list = $('results');
  const top = li.getBoundingClientRect().top - list.getBoundingClientRect().top + list.scrollTop;
  // 見出しは上に残るので、その下に出るところまで動かす
  const group = list.querySelector('li.group');
  const head = group ? group.offsetHeight : 0;
  if (top - head < list.scrollTop) list.scrollTop = top - head;
  else if (top + li.offsetHeight > list.scrollTop + list.clientHeight) {
    list.scrollTop = top + li.offsetHeight - list.clientHeight;
  }
}

function moveSelection(delta) {
  const items = [...$('results').querySelectorAll('li[data-idx]')];
  if (!items.length) return;
  let i = items.findIndex((li) => Number(li.dataset.idx) === ui.selectedIdx);
  i = Math.max(0, Math.min(items.length - 1, (i < 0 ? 0 : i + delta)));
  select(Number(items[i].dataset.idx), false, false);
}

// ---------------------------------------------------------------- 詳細

async function loadDetail(idx) {
  const seq = ++ui.detailSeq;
  let d;
  try {
    d = await api('statement', { idx, gen: ui.generation, ...searchParams() });
  } catch (e) {
    // あとから選んだ文の要求があれば、前の要求の誤りは捨てる（古い 409 で検索をやり直して、選択を先頭に戻さない）
    if (seq !== ui.detailSeq) return;
    if (e.status === 409) {
      const s = await refreshState();
      ui.generation = s.generation || 0;
      return runSearch();
    }
    toast(e.message, true);
    return;
  }
  if (seq !== ui.detailSeq) return;
  ui.detail = d;
  showDetail(d);
  if (d.callersPending) loadGraphCallers(idx, seq);
}

/** 呼び出しの木ができたら、呼び出しの木で見つけた呼び出しを、詳細の呼び出し元に足す */
async function loadGraphCallers(idx, seq) {
  for (let i = 0; i < 300; i++) {
    await new Promise((ok) => setTimeout(ok, 1000));
    if (seq !== ui.detailSeq) return;
    let r;
    try {
      r = await api('callers', { idx, gen: ui.generation });
    } catch (e) {
      // ほかのタブで読み込み直したときは、呼び出し元を欠けたまま表示せず、詳細から取り直す
      if (e.status === 409 && seq === ui.detailSeq) return loadDetail(idx);
      r = { pending: false, callers: [] };
    }
    if (seq !== ui.detailSeq || !ui.detail) return;
    if (r.pending) continue;
    ui.detail.callers = [...ui.detail.callers, ...r.callers];
    ui.detail.callersPending = false;
    const old = $('detail-body').querySelector('.rel-callers');
    if (old) {
      // 作り直すので、選んでいた呼び出し元を選び直す
      const focused = [...old.querySelectorAll('.caller')].indexOf(document.activeElement);
      const callers = renderCallers(ui.detail);
      old.replaceWith(callers);
      if (focused >= 0) callers.querySelectorAll('.caller')[focused].focus({ preventScroll: true });
      // Wrapper の条件の欄の「読んでいない呼び出し元」の数も書き直す。欄を閉じていれば、閉じたままにする
      const oldWrappers = $('d-wrappers');
      const wrappers = renderWrappers(ui.detail);
      if (wrappers) {
        if (oldWrappers) {
          wrappers.open = oldWrappers.open;
          oldWrappers.replaceWith(wrappers);
        } else {
          ($('d-vars') || callers.parentElement).after(wrappers);
        }
      }
    }
    return;
  }
}

function showDetail(d) {
  if (!d) {
    // 選択を消したら、待っている詳細の応答を捨てる。遅れて返った前の文の詳細を表示したり、コピーしたりしない
    ui.detailSeq++;
    ui.detail = null;
  }
  $('detail-empty').hidden = !!d;
  $('detail-body').hidden = !d;
  $('flow-tab').disabled = !d;
  if (!d && ui.pane === 'flow') switchPane('sql');
  markCurrentFile();
  renderDetailScope();
  if (!d) return;
  const badge = $('d-type');
  badge.textContent = d.type;
  badge.className = 'badge t-' + d.type;
  // 文の名前を目立たせ、パッケージは薄くする
  const owner = d.namespace && d.fullId === `${d.namespace}.${d.id}` ? d.namespace : '';
  const dot = owner.lastIndexOf('.');
  $('d-id').replaceChildren(...(owner ? [
    el('span', { class: 'd-pkg', text: owner.slice(0, dot + 1) }),
    el('span', { class: 'd-class', text: owner.slice(dot + 1) + '.' }), el('wbr'), el('b', { text: d.id })] : [el('b', { text: d.fullId })]));
  $('d-id').title = d.fullId;
  $('d-id').actTarget = { kind: 'statement', idx: ui.selectedIdx, fullId: d.fullId, path: d.relativePath };
  setSourceTag($('d-source'), d);
  $('d-db').hidden = !d.databaseId;
  $('d-db').textContent = d.databaseId ? 'databaseId: ' + d.databaseId : '';
  $('d-file').textContent = `${d.relativePath}:${d.startLine}`;
  $('d-file').title = `${d.file}\n${d.startLine}〜${d.endLine} 行`;
  $('raw-tab').textContent = d.rawLang === 'java' ? '元の Java' : '元の XML';
  renderAnalysis(d);
  renderCode(true);
}

/** 文の注意と、呼び出し元 → 文 → テーブルの図、${...} の値、Wrapper の条件を表示する */
function renderAnalysis(d) {
  const a = d.analysis;
  // 解析できたときは書かない（解析できなかった文で目に付くように）
  const notes = [];
  if (a.parsed && a.failed) {
    notes.push(`構文解析: ${a.variants} 通りの SQL のうち ${a.failed} 通りは解析できませんでした（${a.error}）`);
  } else if (!a.parsed && a.heuristic) {
    notes.push(`構文解析できませんでした（${a.error}）。テーブルは FROM などの直後の名前から推定しています。`);
  } else if (!a.parsed) {
    notes.push(a.error);
  }
  notes.push(...d.notes);
  // 検索語を変えて同じ文を表示し直すときは、「＋N」で並べた残り、開いた注意、閉じた欄をそのままにする
  const shown = `${ui.generation} ${ui.selectedIdx}`;
  const same = ui.analysisOf === shown;
  ui.analysisOf = shown;
  if (!same) ui.expanded = new Set();
  const openNotes = same ? [...document.querySelectorAll('.d-notes li.open')].map((li) => li.textContent) : [];
  const closed = same ? ['d-vars', 'd-wrappers'].filter((id) => $(id) && !$(id).open) : [];
  const parts = [
    notes.length ? el('ul', { class: 'd-notes' }, ...notes.map(detailNote)) : null,
    el('div', { class: 'relation' }, renderCallers(d),
      el('div', { class: 'rel-self', 'aria-hidden': 'true' }, el('span', { class: 'rel-verb t-' + d.type, text: d.type })),
      renderTargets(d)),
    renderVariables(d),
    renderWrappers(d),
  ];
  $('d-analysis').replaceChildren(...parts.filter(Boolean));
  markClippedNotes();
  for (const li of document.querySelectorAll('.d-notes li.clipped')) {
    if (openNotes.includes(li.textContent)) {
      li.classList.add('open');
      li.setAttribute('aria-expanded', 'true');
    }
  }
  for (const id of closed) if ($(id)) $(id).open = false;
  if (ui.pendingVar) {
    const name = ui.pendingVar;
    ui.pendingVar = null;
    scrollToVariable(name);
  }
}

/** 文の注意の 1 件。1 行に収まらない分は「…」にし、押すと全文を表示する */
function detailNote(text) {
  const li = el('li', {}, icon('warn'), el('span', { class: 'd-note-text', text }), icon('caret'));
  const toggle = () => {
    // 文字を選んでいるときは、開け閉めしない
    if (!li.classList.contains('clipped') || !window.getSelection().isCollapsed) return;
    li.setAttribute('aria-expanded', String(li.classList.toggle('open')));
  };
  li.addEventListener('click', toggle);
  li.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); toggle(); } });
  return li;
}

/** 1 行に収まっていない注意だけを、押せるようにする。欄の幅が変わったときにも呼ぶ */
function markClippedNotes() {
  for (const li of document.querySelectorAll('.d-notes li:not(.open)')) {
    const text = li.querySelector('.d-note-text');
    const clipped = text.scrollWidth > text.clientWidth;
    li.classList.toggle('clipped', clipped);
    if (clipped) {
      li.setAttribute('role', 'button');
      li.setAttribute('aria-expanded', 'false');
      li.tabIndex = 0;
    } else {
      li.removeAttribute('role');
      li.removeAttribute('aria-expanded');
      li.removeAttribute('tabindex');
    }
  }
}

// 図に続けて並べる数の上限。残りは「＋12」のボタンにまとめる
const MAX_REL_CALLERS = 4;
const MAX_REL_TABLES = 6;
const MAX_REL_COLUMNS = 12;

/** 図の右側。文が使うテーブルごとに、操作と、そのテーブルの列を句ごとに並べる */
function renderTargets(d) {
  const a = d.analysis;
  const cards = a.tables.map((t) => ({ name: t.name, table: t, columns: [] }));
  for (const c of a.columns) {
    const dot = columnDot(c.name);
    const owner = dot > 0 ? c.name.slice(0, dot) : '?';
    let card = cards.find((x) => x.name === owner);
    // 文のテーブルに無い名前の列と、どのテーブルか決まらない列（?.total）も、落とさずに別の札に出す
    if (!card) cards.push(card = { name: owner, table: null, columns: [] });
    card.columns.push({ ...c, short: dot > 0 ? c.name.slice(dot + 1) : c.name });
  }
  const items = cards.map((c) => el('li', { class: 'rel-node' }, tableCard(c)));
  // 見出しの数はテーブルだけを数えるので、ほかの札があれば、並んでいる札の数と合うように添える
  const others = cards.length - a.tables.length;
  return el('section', { class: 'rel-tables' },
    el('h4', { class: 'rel-h' }, icon('table'), 'テーブル', el('span', { class: 'rel-count', text: a.tables.length }),
      others ? el('span', { class: 'rel-count', text: `ほか ${others}`, title: 'テーブルが決まらない列と、この文のテーブルに無い名前の列の札の数' }) : null),
    items.length
      ? el('ul', { class: 'rel-list' }, ...withMore(items, MAX_REL_TABLES, (b) => el('li', { class: 'rel-node' }, b), 'tables'))
      : el('div', { class: 'rel-list' }, el('div', { class: 'rel-node' }, el('div', { class: 'rel-card ghost', text: 'なし' }))));
}

function tableCard(c) {
  const act = { kind: 'table', name: c.name, menu: true };
  const head = c.table
    ? el('div', { class: 'tc-head' },
      el('button', { type: 'button', class: 'tc-name', act, title: opsTip(c.table), onclick: (e) => openMenuUnder(e.currentTarget, act) },
        icon('table'), el('span', { class: 'mono', text: c.name }), icon('caret')),
      dynamicNameTag(c.name),
      opBadges(c.table, true),
      iconButton('funnel', 'このテーブルを使う文に絞り込む', () => addFilter('table', c.name)))
    : el('div', { class: 'tc-head' }, el('span', { class: 'tc-unknown', text: c.name === '?' ? 'テーブルが決まらない列' : c.name }));
  const known = CLAUSES.map(([k]) => k);
  const clauses = [...known, ...new Set(c.columns.flatMap((x) => x.clauses).filter((k) => !known.includes(k)))];
  const rows = clauses.map((k) => {
    const cols = c.columns.filter((x) => x.clauses.includes(k));
    if (!cols.length) return null;
    return el('div', { class: 'tc-row' },
      el('span', { class: 'tc-clause', text: CLAUSE_LABEL[k] || k, ...(COLUMN_CLAUSE_NAMES[k] ? { title: COLUMN_CLAUSE_NAMES[k] } : {}) }),
      el('span', { class: 'tc-cols' }, ...withMore(cols.map((x) => {
        const colAct = { kind: 'col', name: x.name, clauses: x.clauses, menu: true };
        return el('button', {
          type: 'button', class: 'tc-col mono', text: x.short, act: colAct, onclick: (e) => openMenuUnder(e.currentTarget, colAct),
        });
      }), MAX_REL_COLUMNS, (b) => b, `columns ${c.name} ${k}`)));
  });
  return el('div', { class: 'rel-card' + (c.table ? '' : ' ghost') }, head,
    rows.some(Boolean) ? el('div', { class: 'tc-rows' }, ...rows) : null);
}

/** 「コピー」でコピーする、表示しているものの文字。展開した SQL では、札を表示していても札の無い SQL にする */
function currentText() {
  const d = ui.detail;
  if (!d) return null;
  // ファイルを取れなかったときに、前に表示したほかのファイルをコピーしないようにする
  if (ui.view === 'file') return ui.fileData && ui.fileData.path === normPath(d.relativePath) ? ui.fileData.content : null;
  if (ui.view === 'raw') return d.raw;
  return d.plain;
}

function renderCode(scrollToFirst) {
  const d = ui.detail;
  if (!d) return;
  for (const b of document.querySelectorAll('.tabs button')) {
    b.setAttribute('aria-selected', String(b.dataset.view === ui.view));
  }
  $('annotate-label').hidden = ui.view !== 'sql';
  if (ui.view === 'file') {
    renderFileCode(scrollToFirst);
    return;
  }
  let t = currentText();
  let marks = [];
  if (ui.view === 'sql' && $('opt-annotate').checked) {
    marks = conditionMarks(d.annotated.text, d.plain.text);
    // 札の位置を決められなければ、条件が見えなくならないように、コメントのままの SQL を表示する
    if (!marks) {
      t = d.annotated;
      marks = [];
    }
  }
  let tokens;
  if (ui.view === 'sql') tokens = tokenizeSql(t.text, 0, t.text.length);
  else tokens = d.rawLang === 'java' ? tokenizeJava(t.text) : tokenizeXml(t.text);
  const firstLine = ui.view === 'raw' ? d.startLine : 1;
  const code = $('code');
  code.classList.toggle('wrap', $('opt-wrap').checked);
  code.replaceChildren(buildCodeLines(t.text, tokens, t.ranges, firstLine, marks));
  if (ui.view === 'raw') renumberProviderLines(code);
  ui.marks = [...code.querySelectorAll('mark[data-first]')];
  ui.markPos = -1;
  $('match-nav').hidden = ui.marks.length === 0;
  code.scrollLeft = 0;
  if (ui.marks.length && scrollToFirst) {
    gotoMark(0);
  } else {
    code.scrollTop = 0;
    updateMatchPos();
  }
}

/** 文のファイルの中身を取る。同じファイルと同じ検索なら、前に取ったものを使う。取れなければ null */
async function ensureFile(path) {
  const params = searchParams();
  const key = [ui.generation, path, params.q, params.mode, params.case, params.word, params.ids, params.types, params.without].join('\u0001');
  if (ui.fileData && ui.fileKey === key) return ui.fileData;
  try {
    const r = await api('file', { ...params, path, gen: ui.generation });
    ui.fileData = r;
    ui.fileKey = key;
    return r;
  } catch (e) {
    if (e.status !== 409) toast(e.message, true);
    return null;
  }
}

/** 選んだ文のファイルの全体を表示する。ファイルの中の文ごとに、頭に文の名前の行を入れる */
async function renderFileCode(scrollToFirst) {
  const d = ui.detail;
  const code = $('code');
  const data = await ensureFile(normPath(d.relativePath));
  if (ui.detail !== d || ui.view !== 'file') return;
  ui.marks = [];
  if (!data) {
    code.replaceChildren(el('div', { class: 'code-msg', text: 'ファイルを表示できません。' }));
    $('match-nav').hidden = true;
    return;
  }
  const t = data.content;
  const tokens = data.lang === 'java' ? tokenizeJava(t.text) : tokenizeXml(t.text);
  code.classList.toggle('wrap', $('opt-wrap').checked);
  code.replaceChildren(buildCodeLines(t.text, tokens, t.ranges, 1));
  const lines = code.querySelectorAll('.line');
  let current = null;
  for (const s of data.statements) {
    const isCurrent = s.idx === ui.selectedIdx;
    for (let n = s.startLine; n <= Math.min(s.endLine, lines.length); n++) {
      lines[n - 1].classList.add(isCurrent ? 'stmt-current' : 'stmt');
    }
    const first = lines[s.startLine - 1];
    if (!first) continue;
    const label = el('button', {
      type: 'button', class: 'lens-btn',
      'data-tip': isCurrent ? 'いま選んでいる文です。使うテーブルや列は、この欄の上に表示しています。'
        : `押すと、この文を選びます。${s.match ? '' : '\nこの文は今の検索に一致しません。'}`,
      onclick: () => select(s.idx),
    }, el('span', { class: 'badge t-' + s.type, text: s.type }), el('span', { class: 'mono', text: ' ' + s.id }),
    s.match ? null : el('span', { class: 'lens-note', text: '（検索に一致しない文）' }));
    const lens = el('div', { class: 'line lens' + (isCurrent ? ' current' : '') },
      el('span', { class: 'ln' }), el('span', { class: 'lc' }, label));
    first.before(lens);
    if (isCurrent) current = lens;
  }
  ui.marks = [...code.querySelectorAll('mark[data-first]')];
  ui.markPos = -1;
  $('match-nav').hidden = ui.marks.length === 0;
  code.scrollLeft = 0;
  updateMatchPos();
  if (scrollToFirst !== false && current) {
    code.scrollTop = current.offsetTop - code.offsetTop - 8;
  } else if (!current) {
    code.scrollTop = 0;
  }
}

/** パスの区切りを / にそろえる */
function normPath(path) {
  return path.replace(/\\/g, '/');
}

// ---------------------------------------------------------------- ファイルの一覧

let filesSeq = 0;

/** 読み込んだファイルの一覧と、ファイルごとの文の数と検索に一致した文の数を取り直す */
async function loadFiles() {
  // 隠しているときは取らない。表示したときに取り直す
  if ($('files-pane').hidden) return;
  if (!ui.generation) {
    ui.files = [];
    renderFileTree();
    return;
  }
  const seq = ++filesSeq;
  let r;
  try {
    r = await api('files', searchParams());
  } catch (e) {
    return;
  }
  if (seq !== filesSeq) return;
  if (r.generation !== ui.generation) return runSearch();
  ui.files = r.files;
  renderFileTree();
}

function newFolder(name, path) {
  return { name, path, dirs: new Map(), files: [], total: 0, hits: 0 };
}

/** パスの一覧を、フォルダの木にする。フォルダには、中のファイルの文の数を足した数を持たせる */
function buildFileTree(files) {
  const root = newFolder('', '');
  for (const f of files) {
    const parts = f.path.split('/');
    let node = root;
    for (const p of parts.slice(0, -1)) {
      if (!node.dirs.has(p)) node.dirs.set(p, newFolder(p, node.path ? `${node.path}/${p}` : p));
      node = node.dirs.get(p);
      node.total += f.total;
      node.hits += f.hits;
    }
    node.files.push({ ...f, name: parts[parts.length - 1] });
  }
  return root;
}

/** ファイルが無く、中のフォルダが 1 つだけのフォルダは、com/example のように 1 行にまとめる */
function compactFolder(dir) {
  while (dir.files.length === 0 && dir.dirs.size === 1) {
    const [child] = dir.dirs.values();
    dir = { ...child, name: `${dir.name}/${child.name}` };
  }
  return dir;
}

function fileCountText(n) {
  return n.hits === n.total ? `文 ${n.total} 件` : `検索に一致した文 ${n.hits} 件 / 文 ${n.total} 件`;
}

/** 絞り込みのアイコン（じょうご） */
function funnelIcon() {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 16 16');
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(ns, 'path');
  path.setAttribute('d', 'M2 3h12l-4.5 5.2V13l-3-1.4V8.2z');
  svg.append(path);
  return svg;
}

// ファイルの一覧の印の字。無い拡張子は、拡張子の最初の字にする
const FILE_ICON = { xml: 'X', java: 'J', properties: 'P' };

function renderFileTree() {
  const tree = $('file-tree');
  const filter = $('files-filter').value.trim().toLowerCase();
  const hitsOnly = $('files-hits-only').checked;
  const sqlOnly = $('files-sql-only').checked;
  const files = ui.files.filter((f) => (!filter || f.path.toLowerCase().includes(filter))
    && (!hitsOnly || f.hits > 0) && (!sqlOnly || f.total > 0));
  const rows = [];
  // 絞り込むボタンはマウスを乗せた行の文の数の位置に、アイコンで出す（名前の幅を狭めない）
  const filterBtn = (path, what, rowAct) => el('button', {
    type: 'button', class: 'ft-filter', 'aria-label': `${what}の文に絞り込む`,
    'data-tip': `${what}の文だけを、一覧に出します。`, 'data-tip-ex': `file:${path}`,
    'data-tip-result': 'この条件を検索欄に足して、一覧を絞り込みます。',
    act: { ...rowAct, click: 'filter' },
    onclick: (e) => { e.stopPropagation(); addFilter('file', path); },
  }, funnelIcon());
  // CSP で style 属性は使えないので、字下げの深さはスクリプトから入れる
  const indent = (row, depth) => {
    row.style.setProperty('--depth', String(depth));
    return row;
  };
  const walk = (dir, depth) => {
    const dirs = [...dir.dirs.values()].map(compactFolder).sort((a, b) => nameCollator.compare(a.name, b.name));
    for (const d of dirs) {
      // ファイル名で絞り込んでいるときは、見つかったファイルが見えるように、すべて開く
      // （そのあいだは開閉できない。閉じても見た目が変わらず、絞り込みをやめたときに閉じてしまうので）
      const open = !!filter || !ui.closedFolders.has(d.path);
      const toggle = () => {
        if (filter) return;
        if (ui.closedFolders.has(d.path)) ui.closedFolders.delete(d.path);
        else ui.closedFolders.add(d.path);
        localStorage.setItem('closedFolders', JSON.stringify([...ui.closedFolders]));
        renderFileTree();
      };
      const folderAct = { kind: 'folder', path: d.path, open, toggle, click: 'toggle' };
      rows.push(indent(el('li', {
        class: 'ft-row folder' + (d.hits ? '' : ' none') + (d.total ? '' : ' nosql'), role: 'treeitem', tabindex: '-1', act: folderAct,
        'aria-expanded': String(open), 'data-key': 'd:' + d.path,
        'data-tip': `${d.path}\n${d.total ? fileCountText(d) : 'SQL を書いたファイルはありません'}`,
        onclick: toggle,
      }, el('span', { class: 'ft-caret', text: open ? '▾' : '▸' }),
      el('span', { class: 'ft-name', text: d.name }),
      d.total ? filterBtn(d.path, 'このフォルダの下のファイル', folderAct) : null,
      el('span', { class: 'ft-count', text: d.total ? String(d.hits) : '' })), depth));
      if (open) walk(d, depth + 1);
    }
    const sorted = [...dir.files].sort((a, b) => nameCollator.compare(a.name, b.name));
    for (const f of sorted) {
      const ext = f.name.slice(f.name.lastIndexOf('.') + 1).toLowerCase();
      const sql = f.total > 0;
      const fileAct = { kind: 'file', path: f.path, sql, click: 'show' };
      // SQL を書いたファイルは、色の付いた印と文の数で見分けられるようにする
      rows.push(indent(el('li', {
        act: fileAct,
        class: 'ft-row file' + (sql ? ' sql' : ' nosql') + (f.hits || !sql ? '' : ' none'), role: 'treeitem', tabindex: '-1',
        'data-path': f.path, 'data-key': 'f:' + f.path,
        'data-tip': sql
          ? `${f.path}\n${fileCountText(f)}\n押すと、ファイルの全体を詳細の「SQL」のタブに表示します。`
          : `${f.path}\nSQL を書いた文はありません。\n押すと、ファイルを詳細の「ソース」のタブに表示します。`,
        onclick: () => (sql ? showFile(f.path) : showSource({ path: f.path, line: 1 })),
      }, el('span', { class: 'ft-icon ft-' + ext, text: (FILE_ICON[ext] || ext.charAt(0)).toUpperCase() }),
      el('span', { class: 'ft-name', text: f.name }),
      sql ? filterBtn(f.path, 'このファイル', fileAct) : null,
      el('span', { class: 'ft-count', text: sql ? String(f.hits) : '' })), depth));
    }
  };
  walk(buildFileTree(files), 0);
  if (rows.length === 0) {
    rows.push(el('li', { class: 'ft-empty', text: !ui.generation
      ? 'フォルダを読み込むと、読み込んだファイルを表示します。'
      : (filter || hitsOnly || sqlOnly ? '条件に合うファイルがありません。' : 'ファイルがありません。') }));
  }
  // 描き直す前にフォーカスのあった行に、描き直したあともフォーカスを置く
  const focusedKey = tree.contains(document.activeElement) && document.activeElement.dataset
    ? document.activeElement.dataset.key : null;
  tree.replaceChildren(...rows);
  const hitFiles = ui.files.filter((f) => f.hits > 0).length;
  const sqlFiles = ui.files.filter((f) => f.total > 0).length;
  // ファイルの数は、そのファイルだけを表示するチェックボックスの横に出す
  $('files-sql-count').textContent = ui.generation ? `（${sqlFiles}）` : '';
  $('files-hit-count').textContent = ui.generation ? `（${hitFiles}）` : '';
  markCurrentFile();
  const focused = focusedKey && [...tree.querySelectorAll('.ft-row')].find((li) => li.dataset.key === focusedKey);
  if (focused) {
    setTreeFocus(focused);
    focused.focus();
  }
}

/** 右に表示している文のファイルに、一覧で印を付ける */
function markCurrentFile() {
  const path = ui.pane === 'source' && ui.src ? ui.src.path : ui.detail ? normPath(ui.detail.relativePath) : null;
  const tree = $('file-tree');
  for (const li of tree.querySelectorAll('.ft-row.file')) {
    li.classList.toggle('current', li.dataset.path === path);
  }
  // Tab で一覧に入ったときは、表示しているファイルの行（無ければ先頭の行）に止まる
  if (!tree.querySelector('.ft-row[tabindex="0"]') || !tree.contains(document.activeElement)) {
    const row = tree.querySelector('.ft-row.current') || tree.querySelector('.ft-row');
    if (row) setTreeFocus(row);
  }
}

/** ファイルの一覧で、Tab で止まる行を 1 つにする */
function setTreeFocus(row) {
  for (const li of $('file-tree').querySelectorAll('.ft-row[tabindex="0"]')) li.tabIndex = -1;
  row.tabIndex = 0;
}

/** ファイルの一覧のキー操作。↑ ↓ で行を移り、→ ← でフォルダを開け閉めし、Enter で開く */
function fileTreeKeydown(e) {
  const row = e.target;
  if (!row.classList || !row.classList.contains('ft-row')) return;
  const rows = [...$('file-tree').querySelectorAll('.ft-row')];
  const i = rows.indexOf(row);
  const folder = row.classList.contains('folder');
  const open = row.getAttribute('aria-expanded') === 'true';
  let next = null;
  switch (e.key) {
    case 'ArrowDown': next = rows[i + 1]; break;
    case 'ArrowUp': next = rows[i - 1]; break;
    case 'Home': next = rows[0]; break;
    case 'End': next = rows[rows.length - 1]; break;
    case 'ArrowRight':
      if (folder && !open) row.click();
      else if (folder) next = rows[i + 1];
      break;
    case 'ArrowLeft':
      if (folder && open) row.click();
      break;
    case 'Enter':
    case ' ':
      row.click();
      break;
    default:
      return;
  }
  e.preventDefault();
  if (next) {
    setTreeFocus(next);
    next.focus();
  }
}

/** ファイルの全体を右に表示する。ファイルの中の、検索に一致した最初の文（無ければ最初の文）を選ぶ */
let showFileSeq = 0;

async function showFile(path) {
  const seq = ++showFileSeq;
  const data = await ensureFile(path);
  // 続けてほかのファイルを押したときは、前に押したファイルの遅れた応答で選択を変えない
  if (seq !== showFileSeq) return;
  if (!data || !data.statements.length) return;
  const s = data.statements.find((x) => x.match) || data.statements[0];
  ui.view = 'file';
  select(s.idx, true);
}

/**
 * ファイルの一覧を表示するか。狭い画面では手前に重ねて出し、ファイルを開くと閉じるので、
 * 表示しているかを次に開いたときのために残さない
 */
function setFilesShown(shown) {
  if (NARROW.matches) ui.filesDrawer = shown;
  else localStorage.setItem('filesShown', shown ? '1' : '0');
  renderFilesShown();
}

function renderFilesShown() {
  const narrow = NARROW.matches;
  const shown = narrow ? !!ui.filesDrawer : localStorage.getItem('filesShown') !== '0';
  const wasHidden = $('files-pane').hidden;
  $('files-pane').hidden = !shown;
  $('files-splitter').hidden = !shown || narrow;
  $('files-backdrop').hidden = !shown || !narrow;
  $('files-toggle').hidden = shown && !narrow;
  $('lm-files').checked = shown;
  // 隠しているあいだは取っていないので、表示したときに取る。画面を広げて表示に戻ったときも同じ
  if (shown && wasHidden) loadFiles();
}

function initFilesPane() {
  ui.files = [];
  try {
    ui.closedFolders = new Set(JSON.parse(localStorage.getItem('closedFolders') || '[]'));
  } catch (e) {
    ui.closedFolders = new Set();
  }
  renderFilesShown();
  $('files-toggle').addEventListener('click', () => setFilesShown(true));
  $('files-hide').addEventListener('click', () => setFilesShown(false));
  $('files-backdrop').addEventListener('click', () => setFilesShown(false));
  $('files-filter').addEventListener('input', renderFileTree);
  $('file-tree').addEventListener('keydown', fileTreeKeydown);
  $('files-hits-only').addEventListener('change', renderFileTree);
  $('files-sql-only').checked = localStorage.getItem('filesSqlOnly') === '1';
  $('files-sql-only').addEventListener('change', () => {
    localStorage.setItem('filesSqlOnly', $('files-sql-only').checked ? '1' : '0');
    renderFileTree();
  });
  $('files-expand').addEventListener('click', () => {
    ui.closedFolders = new Set();
    localStorage.setItem('closedFolders', '[]');
    renderFileTree();
  });
  $('files-collapse').addEventListener('click', () => {
    const all = new Set();
    const walk = (dir) => {
      for (const d of dir.dirs.values()) {
        all.add(compactFolder(d).path);
        walk(d);
      }
    };
    walk(buildFileTree(ui.files));
    ui.closedFolders = all;
    localStorage.setItem('closedFolders', JSON.stringify([...all]));
    renderFileTree();
  });
  // 幅を変える
  const splitter = $('files-splitter');
  const saved = localStorage.getItem('filesWidth');
  if (saved) document.documentElement.style.setProperty('--files-w', saved);
  splitter.addEventListener('pointerdown', (ev) => {
    splitter.setPointerCapture(ev.pointerId);
    splitter.classList.add('dragging');
    const left = $('main').getBoundingClientRect().left;
    const move = (e) => {
      const px = Math.max(150, Math.min(520, e.clientX - left));
      document.documentElement.style.setProperty('--files-w', px + 'px');
    };
    const up = () => {
      splitter.classList.remove('dragging');
      splitter.removeEventListener('pointermove', move);
      localStorage.setItem('filesWidth', getComputedStyle(document.documentElement).getPropertyValue('--files-w').trim());
    };
    splitter.addEventListener('pointermove', move);
    splitter.addEventListener('pointerup', up, { once: true });
  });
  splitter.addEventListener('dblclick', () => resetSize('filesWidth', '--files-w'));
  renderFileTree();
}

// ---------------------------------------------------------------- 右の欄のタブ（SQL、呼び出しの流れ、ソース）

/** 右の欄のタブを切り替える。name は sql か source */
function switchPane(name) {
  if (!['sql', 'flow', 'source'].includes(name)) return;
  if (name === 'source' && !ui.src) return;
  if (name === 'flow' && ui.selectedIdx === null) return;
  ui.pane = name;
  for (const b of $('pane-tabs').querySelectorAll('button[data-pane]')) {
    b.setAttribute('aria-selected', String(b.dataset.pane === name));
  }
  $('sql-pane').hidden = name !== 'sql';
  $('flow-pane').hidden = name !== 'flow';
  $('source-pane').hidden = name !== 'source';
  if (name === 'flow') showFlow();
  markCurrentFile();
}

// ---------------------------------------------------------------- 呼び出しの流れ

// 呼び出し元が 1 つだけのときに、続けて開く段の数の上限
const MAX_FLOW_AUTO = 20;
let flowSeq = 0;

/** 呼び出しの流れのタブを、一覧で選んだ文に合わせる。同じ文を表示していれば作り直さない */
function showFlow() {
  if (ui.selectedIdx === null) return;
  const f = ui.flow;
  if (f && f.idx === ui.selectedIdx && f.generation === ui.generation) {
    const route = takeFlowRoute(f.idx);
    if (route) startFlowRoute(route);
    return;
  }
  loadFlow(ui.selectedIdx);
}

/**
 * 影響範囲の経路を、呼び出しの流れのタブで開く。path は入口から文を呼ぶメソッドまでのメソッドの番号、
 * via は resultMap のネストした select でこの文を実行する文
 */
function openFlowRoute(idx, path, via) {
  ui.flowRoute = { idx, generation: ui.generation, path: [...path].reverse(), via: via || '' };
  select(idx);
  if (ui.pane !== 'flow') switchPane('flow');
}

/** idx の文について開くように頼まれた経路を取り出す。ほかの文の経路は捨てる */
function takeFlowRoute(idx) {
  const route = ui.flowRoute;
  ui.flowRoute = null;
  return route && route.idx === idx && route.generation === ui.generation ? route : null;
}

/** 経路の、文を呼ぶメソッドの段から開き、経路のメソッドを順に開く */
function startFlowRoute(route) {
  const starts = ui.flow.starts;
  const id = route.path[0];
  let i = starts.findIndex((n) => n.method && n.method.id === id && (n.via || '') === route.via);
  if (i < 0) i = starts.findIndex((n) => n.method && n.method.id === id);
  if (i >= 0) {
    chooseFlowStart(i, route.path.slice(1));
    return;
  }
  toast(FLOW_ROUTE_LOST);
  if (starts.length) chooseFlowStart(0);
}

const FLOW_ROUTE_LOST = '経路のメソッドが呼び出し元の候補に見つからないので、経路のとおりには開けませんでした。候補から選んでください。';

async function loadFlow(idx) {
  const seq = ++flowSeq;
  const route = takeFlowRoute(idx);
  const body = $('flow-body');
  ui.flow = null;
  body.replaceChildren(el('div', { class: 'impact-loading' }, el('div', { class: 'spinner' }),
    el('div', { text: '呼び出し元を調べています…' }),
    el('div', { class: 'note', text: 'はじめて調べるときは、Java のソースをすべて解析するので、時間がかかります。' })));
  let r;
  try {
    r = await api('flow', { idx, gen: ui.generation }, 'GET', () => seq === flowSeq && ui.pane === 'flow');
  } catch (e) {
    if (seq !== flowSeq) return;
    if (e.cancelled) {
      // 呼び出しの流れのタブを開き直すと、もう一度調べる。開くはずだった経路も、そのときに開く
      if (route && !ui.flowRoute) ui.flowRoute = route;
      return;
    }
    body.replaceChildren(el('div', {
      class: 'code-msg', text: e.status === 409 ? '読み込み直したので、文を選び直してください。' : e.message,
    }));
    return;
  }
  if (seq !== flowSeq) return;
  ui.flow = { idx, generation: ui.generation, statement: r.statement, starts: r.starts, start: -1, chain: [], seq: 0 };
  renderFlow();
  if (route) startFlowRoute(route);
  else if (r.starts.length) chooseFlowStart(0);
}

const FLOW_HELP = '文を呼ぶメソッドを 1 段目に、その呼び出し元を 2 段目、3 段目と下へ並べます。'
  + '呼び出し元が 1 つなら続けて開き、2 つ以上なら段の下で選んだ候補を開きます。'
  + 'いちばん上の行は入口から文までの経路で、名前を押すとその段に移ります。'
  + 'コードでは、上の段を呼んでいる行の背景に色を付け、文を直接呼んでいる行に橙色の線を引きます。';

/** 見出しと、文を呼び出している所の候補 */
function renderFlow() {
  const f = ui.flow;
  f.startBox = el('div', { class: 'flow-chips' }, ...f.starts.map((n, i) => flowChip({
    name: n.method ? n.method.name : 'メソッドの外',
    where: `${n.path.split('/').pop()}:${n.line}`,
    entry: n.method && n.method.entry,
    via: n.via,
    note: n.note,
    tip: `${n.path}:${n.line}\n押すと、ここから呼び出し元をさかのぼります。`,
    onclick: () => chooseFlowStart(i),
  })));
  f.chainBox = el('div', { class: 'flow-chain' });
  f.pathBox = el('div', { class: 'flow-path', hidden: '' });
  $('flow-body').replaceChildren(
    f.pathBox,
    el('div', { class: 'flow-head' },
      el('div', { class: 'flow-title' }, el('code', { text: f.statement }), ' を呼び出している所',
        f.starts.length ? el('button', {
          type: 'button', class: 'icon-btn flow-help', text: '?', 'aria-label': '呼び出しの流れの見方', 'data-tip': FLOW_HELP,
        }) : null),
      f.starts.length ? f.startBox
        : el('p', { class: 'muted', text: `Java のコードに、この文の呼び出し元が見つかりません。${CALLERS_NONE_NOTE}` })),
    f.chainBox);
}

/** いちばん上の行。開いた段を、入口から文までの順に並べる */
function updateFlowPath() {
  const f = ui.flow;
  const parts = [];
  const arrow = () => el('span', { class: 'imp-arrow', text: '→' });
  const top = f.chain[f.chain.length - 1];
  // すでに開いたメソッド（くり返し）しか呼び出し元が無ければ、その先は無い
  if (top && top.method && top.callers.some((c) => !f.chain.some((n) => n.method && n.method.id === c.method.id))) {
    parts.push(el('span', {
      class: 'flow-path-more', text: '…',
      'data-tip': `さらに上に、呼び出し元が ${top.callerCount} 個あります。いちばん下の段の候補を押すと、続きを開きます。`,
    }), arrow());
  }
  for (let k = f.chain.length - 1; k >= 0; k--) {
    const n = f.chain[k];
    const m = n.method;
    if (k < f.chain.length - 1) {
      parts.push(arrow());
      const multi = impactMultiBadge(f.chain[k + 1].alternatives || 0);
      if (multi) parts.push(multi);
    }
    if (k === f.chain.length - 1 && m && m.entry) {
      parts.push(el('span', { class: 'imp-kind', text: m.entry.kindLabel, 'data-tip': m.entry.label }));
    }
    parts.push(el('button', {
      type: 'button', class: 'linkish mono flow-path-step', text: m ? m.name : 'メソッドの外',
      'data-tip': `${n.path}:${n.line}\n押すと、${k + 1} 段目に移ります。`,
      onclick: () => scrollToFlowCard(n),
    }));
  }
  if (f.chain.length) {
    if (f.chain[0].note) parts.push(arrow(), impactNoteBadge(f.chain[0].note));
    if (f.chain[0].via) parts.push(arrow(), impactViaBadge(f.chain[0].via));
    parts.push(arrow(), el('span', { class: 'mono flow-path-stmt', text: shortStatementId(f.statement), 'data-tip': f.statement }));
  }
  f.pathBox.replaceChildren(...parts);
  f.pathBox.hidden = !f.chain.length;
}

/** 段を、いちばん上の行に隠れないところまで動かす */
function scrollToFlowCard(node) {
  const body = $('flow-body');
  body.scrollTo({ top: Math.max(0, node.card.offsetTop - ui.flow.pathBox.offsetHeight - 6), behavior: 'smooth' });
}

/** route は、続けて開く経路のメソッドの番号（文に近い順） */
function chooseFlowStart(i, route) {
  const f = ui.flow;
  f.start = i;
  f.seq++;
  [...f.startBox.children].forEach((b, j) => setChipSelected(b, j === i));
  f.chain = [];
  f.chainBox.replaceChildren();
  const node = f.starts[i];
  appendFlowNode(node);
  continueFlow(node, route);
}

/** route が残っていれば経路の次のメソッドを開き、無ければ呼び出し元が 1 つだけのときに続けて開く */
function continueFlow(node, route) {
  if (route && route.length && node.method) {
    const i = node.callers.findIndex((c) => c.method.id === route[0]);
    if (i >= 0) {
      chooseFlowCaller(ui.flow.chain.length - 1, i, true, route.slice(1));
      return;
    }
    // 呼び出し元の候補は 100 個までなので、経路のメソッドが候補に入っていないことがある
    toast(FLOW_ROUTE_LOST);
    return;
  }
  autoFollow(node);
}

/** level 段目のメソッドの、i 番目の呼び出し元を開く。下の段は閉じる */
async function chooseFlowCaller(level, i, auto, route) {
  const f = ui.flow;
  const node = f.chain[level];
  const c = node.callers[i];
  const seq = ++f.seq;
  for (const n of f.chain.splice(level + 1)) n.card.remove();
  updateFlowPath();
  [...node.card.querySelectorAll('.flow-callers .flow-chip')].forEach((b, j) => setChipSelected(b, j === i));
  let next;
  try {
    next = await api('flow', {
      gen: ui.generation, method: c.method.id, line: c.line, callee: node.method.name.split('.').pop(),
    }, 'GET', () => ui.flow === f && seq === f.seq);
  } catch (e) {
    if (ui.flow !== f || seq !== f.seq) return;
    setChipSelected(node.card.querySelectorAll('.flow-callers .flow-chip')[i], false);
    toast(e.status === 409 ? '読み込み直したので、文を選び直してください。' : e.message, true);
    return;
  }
  if (ui.flow !== f || seq !== f.seq) return;
  next.alternatives = c.alternatives || 0;
  appendFlowNode(next);
  if (!auto) next.card.scrollIntoView({ block: 'nearest' });
  continueFlow(next, route);
}

/** 呼び出し元が 1 つだけで、まだ開いていないメソッドなら、続けて開く */
function autoFollow(node) {
  const f = ui.flow;
  const level = f.chain.length - 1;
  if (level + 1 >= MAX_FLOW_AUTO || !node.method || node.callers.length !== 1) return;
  if (f.chain.some((n) => n.method && n.method.id === node.callers[0].method.id)) return;
  chooseFlowCaller(level, 0, true);
}

function appendFlowNode(node) {
  const f = ui.flow;
  const level = f.chain.length;
  f.chain.push(node);
  node.card = flowCard(node, level);
  f.chainBox.append(node.card);
  updateFlowPath();
  // メソッドが長くて枠より高いときは、呼び出しの行が見えるところまで枠の中を動かす
  const box = node.card.querySelector('.flow-code');
  const target = box && box.querySelector('.line.target');
  if (target) box.scrollTop = Math.max(0, target.offsetTop - box.clientHeight / 3);
}

function setChipSelected(b, on) {
  b.classList.toggle('selected', on);
  b.setAttribute('aria-pressed', String(on));
}

/** 呼び出し元の候補の札 */
function flowChip({ name, where, entry, via, note, alternatives, loop, tip, onclick }) {
  return el('button', {
    type: 'button', class: 'flow-chip' + (loop ? ' loop' : ''), 'aria-pressed': 'false', 'data-tip': tip, onclick,
  },
  entry ? el('span', { class: 'imp-kind', text: entry.kindLabel }) : null,
  el('span', { class: 'flow-chip-name mono', text: name }),
  el('span', { class: 'flow-chip-where mono', text: where }),
  via ? el('span', { class: 'imp-via mono', text: `${shortStatementId(via)}（resultMap）` }) : null,
  impactNoteBadge(note),
  alternatives >= 2 ? el('span', { class: 'imp-multi', text: `実装 ${alternatives} 個` }) : null,
  loop ? el('span', { class: 'muted', text: '（くり返し）' }) : null);
}

/** 1 段分。メソッドの見出しとコード、その呼び出し元の候補 */
function flowCard(node, level) {
  const m = node.method;
  const link = level > 0 ? el('div', { class: 'flow-link' },
    el('span', { text: '↑ 上の段を呼んでいる' }),
    impactMultiBadge(node.alternatives || 0)) : null;
  const head = el('div', { class: 'flow-card-head' },
    el('span', { class: 'flow-step', text: String(level + 1) }),
    m ? impactMethodButton(m, node.line) : el('span', { class: 'mono', text: 'メソッドの外' }),
    m && m.entry ? el('span', { class: 'imp-kind', text: m.entry.kindLabel }) : null,
    m && m.entry ? el('span', { class: 'imp-label mono', text: m.entry.label }) : null,
    impactNoteBadge(node.note),
    node.via ? impactViaBadge(node.via) : null,
    el('button', {
      type: 'button', class: 'linkish flow-where mono', text: `${node.path.split('/').pop()}:${node.line}`,
      'data-tip': `${node.path}:${node.line}\n押すと、「ソース」のタブにこのファイルのこの行を表示します。`,
      onclick: () => showSource({ path: node.path, line: node.line }),
    }));
  return el('section', { class: 'flow-step-box' }, link,
    el('div', { class: 'flow-card' }, head, flowCode(node), flowCallers(node, level)));
}

/**
 * メソッドのコード。上の段のメソッド（1 段目では文）を呼んでいる行に印を付け、その行で呼んでいる名前に色を付ける。
 * 2 段目から先の段でも、文を直接呼んでいる行（Service から mapper のメソッドを呼ぶ行など）に別の印を付け、文の名前に色を付ける
 */
function flowCode(node) {
  if (node.error) return el('div', { class: 'code-msg', text: node.error });
  const text = node.text;
  const starts = [0];
  for (let i = text.indexOf('\n'); i >= 0; i = text.indexOf('\n', i + 1)) starts.push(i + 1);
  const at = node.line - node.start;
  const ranges = [];
  const seen = new Set();
  // i 行目（0 から数える）で呼んでいる name に色を付ける。all なら、行の中のすべての name に付ける
  const markName = (i, name, all) => {
    if (!name || i < 0 || i >= starts.length) return;
    const s = starts[i];
    const e = i + 1 < starts.length ? starts[i + 1] - 1 : text.length;
    const re = new RegExp(`(?<![\\p{L}\\p{N}_$])${name.replace(/[$]/g, '\\$&')}(?![\\p{L}\\p{N}_$])`, 'gu');
    for (const hit of text.slice(s, e).matchAll(re)) {
      if (!seen.has(s + hit.index)) {
        seen.add(s + hit.index);
        ranges.push([s + hit.index, s + hit.index + name.length]);
      }
      if (!all) break;
    }
  };
  markName(at, node.callee, false);
  // 文を直接呼んでいる行（0 から数える）と、その行の説明。resultMap のネストした select で動く文では、コードが呼ぶのは via の文
  const statementCalls = new Map();
  // 長いメソッドで、表示していない所にある呼び出しの行
  const hidden = new Set();
  const statement = ui.flow ? shortStatementId(ui.flow.statement) : '';
  for (const st of ui.flow ? ui.flow.starts : []) {
    if (st.path !== node.path) continue;
    const i = st.line - node.start;
    if (i < 0 || i >= starts.length) {
      if (node.method && st.line >= node.method.line && st.line <= node.method.endLine) hidden.add(st.line);
      continue;
    }
    const tip = st.via
      ? `この行で ${shortStatementId(st.via)} を呼んでいます。resultMap のネストした select で ${statement} も実行します。`
      : `この行で ${statement} を呼んでいます。`;
    if (!statementCalls.has(i)) statementCalls.set(i, new Set());
    statementCalls.get(i).add(tip);
    markName(i, st.callee, true);
  }
  ranges.sort((a, b) => a[0] - b[0]);
  const box = el('div', { class: 'code flow-code' + ($('opt-wrap').checked ? ' wrap' : '') });
  box.append(buildCodeLines(text, tokenizeJava(text), ranges, node.start));
  const lines = box.querySelectorAll('.line');
  for (const [i, tips] of statementCalls) {
    lines[i].classList.add('stmt-call');
    lines[i].setAttribute('data-tip', [...tips].join('\n'));
  }
  const target = lines[at];
  if (target) target.classList.add('target');
  if (node.clipped) {
    const outside = hidden.size ? `表示していない所にも ${statement} を呼んでいる行が ${hidden.size} 行あります。` : '';
    box.prepend(el('div', { class: 'flow-clip', text: `メソッドが長いので、呼び出しの行の前後 ${node.text.split('\n').length} 行だけを表示しています。${outside}` }));
  }
  return box;
}

/** メソッドの呼び出し元の候補。無ければ、そこで終わる理由 */
function flowCallers(node, level) {
  const m = node.method;
  if (!m) {
    return el('div', { class: 'flow-end muted', text: 'メソッドの外（フィールドの初期値など）での呼び出しなので、ここから先はたどっていません。' });
  }
  if (!node.callers.length) {
    return el('div', { class: 'flow-end' },
      el('span', {
        class: 'muted',
        text: m.entry ? `${withParticle(m.entry.kindLabel, 'の')}入口です。これ以上さかのぼる呼び出し元はありません。`
          : '呼び出し元が見つかりません。',
      }),
      m.entry ? null : impactPrivateBadge(m));
  }
  const opened = new Set(ui.flow.chain.slice(0, level + 1).map((n) => n.method && n.method.id));
  return el('div', { class: 'flow-callers' },
    el('span', { class: 'flow-callers-label', text: `呼び出し元（${node.callerCount}）` }),
    ...node.callers.map((c, i) => flowChip({
      name: c.method.name,
      where: `${c.method.file.split(/[\\/]/).pop()}:${c.line}`,
      entry: c.method.entry,
      alternatives: c.alternatives,
      loop: opened.has(c.method.id),
      tip: `${c.method.file}:${c.line}\n押すと、このメソッドを下の段に開きます。`,
      onclick: () => chooseFlowCaller(level, i, false),
    })),
    node.callerCount > node.callers.length
      ? el('span', { class: 'muted', text: `ほかに ${node.callerCount - node.callers.length} 個` }) : null);
}

// ---------------------------------------------------------------- ソースのタブ

// Java の識別子に使う文字
const IDENT_CHAR = /[\p{L}\p{N}_$]/u;
// 行の中で、語の前に型が書いてあれば宣言（String name、List<User> users、final int[] ids）
const DECL_BEFORE = /(?:^|[\s(,<])(?:final\s+)?[\p{L}_$][\p{L}\p{N}_$.]*(?:<[^()=;]*>)?(?:\[\])*\s+$/u;
const NOT_TYPE_WORDS = new Set(['return', 'new', 'throw', 'throws', 'else', 'case', 'yield', 'assert', 'package',
  'import', 'instanceof', 'extends', 'implements', 'permits']);
const ASSIGN_AFTER = /^\s*(?:[-+*/%&|^]|<<|>>>?)?=(?!=)|^\s*(?:\+\+|--)/;
const MAX_WORD_USES = 500;

/**
 * 呼び出し元や影響範囲のメソッドのファイルを、ソースのタブに色付けして表示し、その行に移る。
 * target は /api/source と /api/open に渡す値（{ idx, caller }、{ method, line }、{ path, line } のどれか）。
 * 表示した場所は、戻る・進むのために履歴に積む
 */
let sourceSeq = 0;
async function showSource(target, word = null) {
  const seq = ++sourceSeq;
  const r = await fetchSource(target);
  // 読んでいるあいだに別の場所を開いたら、あとから開いたほうを表示する
  if (!r || seq !== sourceSeq) return;
  saveSourceScroll();
  ui.srcHist.splice(ui.srcPos + 1);
  ui.srcHist.push({ path: r.path, line: r.line, word, scrollTop: null });
  ui.srcPos = ui.srcHist.length - 1;
  renderSource(r, ui.srcHist[ui.srcPos]);
}

/** ファイルの中身を読む。同じファイルを続けて表示するときは、読み直さない */
async function fetchSource(target) {
  if (target.path && ui.src && ui.src.path === target.path && ui.src.generation === ui.generation) {
    return { ...ui.src, line: target.line || 1 };
  }
  try {
    const r = await api('source', { ...target, gen: ui.generation });
    r.generation = ui.generation;
    r.tokens = r.lang === 'java' ? tokenizeJava(r.text) : r.lang === 'xml' ? tokenizeXml(r.text) : [];
    r.lineStarts = [0];
    for (let i = r.text.indexOf('\n'); i >= 0; i = r.text.indexOf('\n', i + 1)) r.lineStarts.push(i + 1);
    return r;
  } catch (e) {
    toast(e.status === 409 ? '読み込み直したので、選び直してください。' : e.message, true);
    return null;
  }
}

/** いま表示している場所のスクロールの位置を、履歴に覚えておく */
function saveSourceScroll() {
  const h = ui.srcHist[ui.srcPos];
  if (h && ui.src && h.path === ui.src.path) h.scrollTop = $('source-code').scrollTop;
}

/** 履歴の pos 番目の場所に戻る（進む） */
async function moveSourceHistory(delta) {
  const pos = ui.srcPos + delta;
  const h = ui.srcHist[pos];
  if (!h) return;
  const seq = ++sourceSeq;
  const r = await fetchSource({ path: h.path, line: h.line });
  if (!r || seq !== sourceSeq) return;
  saveSourceScroll();
  ui.srcPos = pos;
  renderSource(r, h);
}

/** ファイルを表示し、h.line の行に印を付ける。h.word があれば、その語に色を付ける */
function renderSource(r, h) {
  ui.src = r;
  $('source-tab').disabled = false;
  // ソースのタブは、選んだ文とは別のファイルを表示することがあるので、タブにファイル名を出す
  $('source-tab-name').textContent = r.path.slice(r.path.lastIndexOf('/') + 1);
  switchPane('source');
  showSide('detail');
  const slash = r.path.lastIndexOf('/') + 1;
  $('source-title').replaceChildren(
    el('span', { class: 'source-dir', text: r.path.slice(0, slash) }),
    el('span', { class: 'source-name', text: `${r.path.slice(slash)}:${h.line}` }));
  $('source-title').title = r.file;
  $('source-back').disabled = ui.srcPos <= 0;
  $('source-forward').disabled = ui.srcPos >= ui.srcHist.length - 1;
  const code = $('source-code');
  code.classList.toggle('wrap', $('opt-wrap').checked);
  const uses = h.word ? wordUses(r, h.word.name) : [];
  code.replaceChildren(buildCodeLines(r.text, r.tokens, uses.map((u) => [u.s, u.e]), 1));
  const lines = code.querySelectorAll('.line');
  markStatementCalls(r, lines);
  const target = lines[h.line - 1];
  if (target) target.classList.add('target');
  hideTip();
  if (h.word) {
    for (const m of lines[h.word.line - 1]?.querySelectorAll('mark') || []) m.classList.add('current');
  }
  renderWordPanel(r, h, uses);
  renderOutline(r);
  code.scrollLeft = 0;
  if (h.scrollTop !== null) code.scrollTop = h.scrollTop;
  else if (target) target.scrollIntoView({ block: 'center' });
  else code.scrollTop = 0;
  updateOutline();
  // ファイルの一覧をキーボードでたどっているときは、フォーカスを一覧に残す
  if (!$('file-tree').contains(document.activeElement)) code.focus({ preventScroll: true });
}

/** 文（mapper のメソッド）を呼んでいる行の番号に印を付け、押すとその文を表示できるようにする */
function markStatementCalls(r, lines) {
  const byLine = new Map();
  for (const c of r.statementCalls || []) {
    if (!byLine.has(c.line)) byLine.set(c.line, []);
    byLine.get(c.line).push(c.label);
  }
  for (const [line, labels] of byLine) {
    const lineEl = lines[line - 1];
    if (!lineEl) continue;
    lineEl.classList.add('stmt-call');
    lineEl.querySelector('.ln').setAttribute('data-tip',
      `この行で ${labels.join('、')} を呼んでいます。行番号を押すと、「SQL」のタブに表示します。`);
  }
}

/** line 行で呼んでいる文を「SQL」のタブに表示する。文が 2 つ以上なら、選ぶメニューを x, y に出す */
function openStatementCall(line, x, y) {
  const calls = (ui.src.statementCalls || []).filter((c) => c.line === line);
  if (calls.length === 1) openStatement(calls[0].idx);
  else if (calls.length > 1) {
    openMenu({
      title: `${line} 行で呼んでいる文`,
      items: calls.map((c) => ({ label: c.label, run: () => openStatement(c.idx) })),
    }, x, y);
  }
}

/**
 * ソースのメソッド（Java）か文（XML の select や sql）の一覧。label、名前を書いた行 line、前の Javadoc や
 * アノテーションを含めた始めの行 head、終わりの行 end。
 * Java は宣言の色（jd）を付けた名前のうち、引数のあとに本体の波かっこか「;」が続くもの
 */
function sourceOutline(r) {
  if (r.outline) return r.outline;
  const out = [];
  if (r.lang === 'java') {
    const { events, blocks } = brackets(r);
    const blockAt = new Map(blocks.map((b) => [b[0], b]));
    let ei = 0;
    for (const t of r.tokens) {
      if (t.c !== 'jd') continue;
      while (ei < events.length && events[ei][0] < t.e) ei++;
      if (ei >= events.length || events[ei][1] !== '(') continue;
      let depth = 0;
      let close = -1;
      for (let j = ei; j < events.length; j++) {
        const ch = events[j][1];
        if (ch === '(') depth++;
        else if (ch === ')' && --depth === 0) { close = events[j][0]; break; }
      }
      if (close < 0) continue;
      // throws を飛ばして、本体の { か、本体の無い宣言の ; を探す
      let p = close + 1;
      while (p < r.text.length && p < close + 400 && r.text[p] !== '{' && r.text[p] !== ';') p++;
      const block = blockAt.get(p);
      if (r.text[p] !== ';' && !block) continue;
      const params = r.text.slice(events[ei][0] + 1, close).replace(/\s+/g, ' ').trim();
      const name = r.text.slice(t.s, t.e);
      const label = `${name}(${params.length > 40 ? params.slice(0, 40) + '…' : params})`;
      const line = lineOf(r, t.s);
      // 宣言の前の Javadoc、コメント、アノテーションの行も、そのメソッドの所とする
      let head = line;
      while (head > 1 && /^\s*(?:@|\/\/|\/\*|\*)/.test(sourceLineText(r, head - 1))) head--;
      out.push({ label, line, head, end: lineOf(r, block ? block[1] : p) });
    }
  } else if (r.lang === 'xml') {
    const re = /<(select|insert|update|delete|sql|resultMap)\b[^>]*?\bid\s*=\s*["']([^"']+)["'][^>]*?(\/?)>/g;
    for (const m of r.text.matchAll(re)) {
      const close = m[3] ? -1 : r.text.indexOf(`</${m[1]}>`, m.index);
      const line = lineOf(r, m.index);
      out.push({ label: `${m[1]} ${m[2]}`, line, head: line, end: lineOf(r, close >= 0 ? close : m.index + m[0].length) });
    }
  }
  r.outline = out;
  return out;
}

/** ツールバーのメソッドの一覧を作り直す */
function renderOutline(r) {
  const sel = $('source-outline');
  const items = sourceOutline(r);
  sel.hidden = !items.length;
  const what = r.lang === 'xml' ? '文' : 'メソッド';
  sel.setAttribute('aria-label', `${what}に移る`);
  sel.dataset.tip = `いま表示している${what}です。選ぶと、その${what}に移ります。`;
  sel.replaceChildren(
    el('option', { value: '', disabled: '', text: `（${what}の外）` }),
    ...items.map((it, i) => el('option', { value: String(i), text: `${it.label}　${it.line} 行` })));
}

/** r の line 行（1 から）の文字 */
function sourceLineText(r, line) {
  const end = line < r.lineStarts.length ? r.lineStarts[line] - 1 : r.text.length;
  return r.text.slice(r.lineStarts[line - 1], end);
}

/**
 * 表示している所を含む、いちばん内側のメソッドを、メソッドの一覧で選ぶ。表示している所は、移った行（印を付けた行）が
 * 欄に見えていればその行、見えていなければ欄のいちばん上の行
 */
function updateOutline() {
  const sel = $('source-outline');
  if (sel.hidden || !ui.src || ui.pane !== 'source') return;
  const code = $('source-code');
  const rect = code.getBoundingClientRect();
  const target = code.querySelector('.line.target');
  const tr = target && target.getBoundingClientRect();
  let lineEl = tr && tr.top >= rect.top && tr.bottom <= rect.bottom ? target : null;
  if (!lineEl) {
    const hit = document.elementFromPoint(rect.left + rect.width / 2, rect.top + 12);
    lineEl = hit && code.contains(hit) ? hit.closest('.line') : null;
  }
  if (!lineEl) return;
  const line = Number(lineEl.querySelector('.ln').textContent);
  let best = -1;
  sourceOutline(ui.src).forEach((it, i) => {
    if (it.head <= line && line <= it.end) best = i;
  });
  sel.value = best >= 0 ? String(best) : '';
}

/** offset の文字がある行の番号（1 から） */
function lineOf(r, offset) {
  let lo = 0;
  let hi = r.lineStarts.length - 1;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    if (r.lineStarts[mid] <= offset) lo = mid;
    else hi = mid - 1;
  }
  return lo + 1;
}

/** ファイルの中で name が出てくる場所。宣言か代入かも決める */
function wordUses(r, name) {
  const re = new RegExp(`(?<![\\p{L}\\p{N}_$])${name.replace(/[$]/g, '\\$&')}(?![\\p{L}\\p{N}_$])`, 'gu');
  const uses = [];
  for (const m of r.text.matchAll(re)) {
    const s = m.index;
    const e = s + name.length;
    const line = lineOf(r, s);
    const lineStart = r.lineStarts[line - 1];
    const lineEnd = line < r.lineStarts.length ? r.lineStarts[line] - 1 : r.text.length;
    const before = r.text.slice(lineStart, s);
    const after = r.text.slice(e, lineEnd);
    uses.push({ s, e, line, kind: useKind(r.lang, before, after) });
  }
  return uses;
}

/** 語の前後の文字から、宣言（decl）か代入（assign）かを決める。どちらでもなければ空文字 */
function useKind(lang, before, after) {
  if (lang === 'xml') return /\bid\s*=\s*["']$/.test(before) ? 'decl' : '';
  const trimmed = before.trimStart();
  if (trimmed.startsWith('//') || trimmed.startsWith('*') || trimmed.startsWith('/*')) return '';
  if (/\b(?:class|interface|enum|record)\s+$/.test(before)) return 'decl';
  const typed = DECL_BEFORE.test(before) && !NOT_TYPE_WORDS.has(lastWord(before));
  if (typed && /^\s*(?:[=;,:)(]|$)/.test(after) && !/^\s*==/.test(after)) return 'decl';
  if (ASSIGN_AFTER.test(after) || /(?:\+\+|--)\s*$/.test(before)) return 'assign';
  return '';
}

function lastWord(s) {
  const m = s.match(/([\p{L}\p{N}_$]+)\s*$/u);
  return m ? m[1] : '';
}

const USE_KIND_LABEL = { decl: '宣言', assign: '代入' };

/** 下の欄に、語が出てくる行と定義の候補を並べる */
function renderWordPanel(r, h, uses) {
  $('word-hint').hidden = !!h.word;
  $('word-body').hidden = !h.word;
  $('word-panel').classList.toggle('open', !!h.word);
  if (!h.word) return;
  const { name } = h.word;
  $('word-name').textContent = name;
  const lineCount = new Set(uses.map((u) => u.line)).size;
  $('word-count').textContent = `このファイルの ${lineCount} 行に出てきます`;
  const byLine = new Map();
  for (const u of uses) {
    const prev = byLine.get(u.line);
    if (!prev || (!prev.kind && u.kind)) byLine.set(u.line, u);
  }
  const items = [...byLine.values()].slice(0, MAX_WORD_USES).map((u) => {
    const lineStart = r.lineStarts[u.line - 1];
    const lineEnd = u.line < r.lineStarts.length ? r.lineStarts[u.line] - 1 : r.text.length;
    const text = r.text.slice(lineStart, lineEnd).trim();
    const go = () => gotoSourceLine(u.line, h.word);
    return el('li', { class: u.line === h.word.line ? 'current' : '' },
      el('button', {
        type: 'button', class: 'word-use', onclick: go, title: `${u.line} 行に移ります`,
        act: { kind: 'loc', path: r.path, line: u.line, show: go, click: 'show' },
      },
        el('span', { class: 'ln', text: String(u.line) }),
        u.kind ? el('span', { class: 'use-kind ' + u.kind, text: USE_KIND_LABEL[u.kind] }) : null,
        el('span', { class: 'mono use-text', text: text.length > 160 ? text.slice(0, 160) + '…' : text })));
  });
  $('word-uses').replaceChildren(...items);
  renderDefinitions(h);
}

/** 履歴の場所 h で選んだ語の定義の候補。読み込み直したら探し直す */
function loadDefinitions(h) {
  if (!h.defs || h.defs.generation !== ui.generation) {
    const word = h.word;
    const { name, line } = word;
    const promise = api('definition', { gen: ui.generation, path: h.path, atLine: line, name }, 'GET',
      () => ui.srcHist[ui.srcPos] === h && h.word === word);
    h.defs = { generation: ui.generation, promise };
    promise.catch(() => { if (h.defs && h.defs.promise === promise) h.defs = null; });
  }
  return h.defs.promise;
}

/** 定義の候補を探して、下の欄に並べる。jump なら、候補が 1 つに決まるときにそこへ移る */
async function renderDefinitions(h, jump = false) {
  const list = $('word-defs');
  const word = h.word;
  const { name, line } = word;
  list.replaceChildren(el('li', { class: 'muted', text: '探しています…' }));
  let res;
  try {
    res = await loadDefinitions(h);
  } catch (e) {
    if (ui.srcHist[ui.srcPos] === h && h.word === word) {
      $('word-defs-title').textContent = '定義';
      list.closest('.word-cols').classList.remove('declared');
      list.replaceChildren(el('li', { class: 'muted', text: e.status === 409 ? '読み込み直したので、選び直してください。' : e.message }));
    }
    return;
  }
  // 探しているあいだに、ほかの場所に移ったか、ほかの語を選んだ
  if (ui.srcHist[ui.srcPos] !== h || h.word !== word) return;
  const defs = res.definitions;
  const callers = res.callers || [];
  $('word-defs-title').textContent = res.declared ? 'このメソッドの文、親と子のメソッド、呼び出し元' : '定義';
  list.closest('.word-cols').classList.toggle('declared', !!res.declared);
  const decls = ui.src ? wordUses(ui.src, name).filter((u) => u.kind === 'decl' && u.line !== line) : [];
  const items = defs.map((d) => {
    if (d.kind === 'statement') {
      return el('li', {},
        el('button', {
          type: 'button', class: 'word-def stmt', onclick: () => openStatement(d.idx), title: 'この文の SQL を「SQL」のタブに表示します',
          act: { kind: 'statement', idx: d.idx, path: d.path, click: 'show' },
        },
          el('span', { class: 'def-kind', text: 'SQL' }),
          el('span', { class: 'mono', text: d.label })));
    }
    return el('li', {},
      el('button', {
        type: 'button', class: 'word-def', onclick: () => showSource({ path: d.path, line: d.line }), title: `${d.path}:${d.line}`,
        act: { kind: 'loc', path: d.path, line: d.line, click: 'show' },
      },
        el('span', { class: 'def-kind', text: DEF_KIND_LABEL[d.kind] || 'メソッド', title: DEF_KIND_TIP[d.kind] || '' }),
        el('span', { class: 'mono', text: d.label }),
        el('span', { class: 'muted def-path', text: `${d.path.split('/').pop()}:${d.line}` })));
  });
  if (!res.declared) {
    // 候補が多いときは上限の数までしか返らないので、残りの数を書く
    const shownDefs = defs.filter((d) => d.kind !== 'statement').length;
    const shownStmts = defs.length - shownDefs;
    if (res.definitionCount > shownDefs) {
      items.push(el('li', { class: 'muted', text: `定義の候補がほかに ${res.definitionCount - shownDefs} 個あります（${shownDefs} 個まで表示します）。` }));
    }
    if (res.sameIdCount > shownStmts) {
      items.push(el('li', { class: 'muted', text: `同じ id の文がほかに ${res.sameIdCount - shownStmts} 件あります（${shownStmts} 件まで表示します）。` }));
    }
  }
  if (res.declared) {
    const shownRelated = defs.filter((d) => d.kind === 'super' || d.kind === 'override').length;
    if (res.relatedCount > shownRelated) {
      items.push(el('li', { class: 'muted', text: `親と子のメソッドがほかに ${res.relatedCount - shownRelated} 個あります（${shownRelated} 個まで表示します）。` }));
    }
    items.push(el('li', { class: 'word-sub', text: `呼び出し元（${res.callerCount}）` }));
    for (const c of callers) {
      items.push(el('li', {},
        el('button', {
          type: 'button', class: 'word-def', onclick: () => showSource({ path: c.path, line: c.line }), title: `${c.path}:${c.line}`,
          act: { kind: 'loc', path: c.path, line: c.line, click: 'show' },
        },
          el('span', { class: 'mono', text: c.label }),
          c.alternatives > 1 ? el('span', {
            class: 'def-alt', text: '候補',
            title: `インターフェースや親クラスの型の変数からの呼び出しです。動くメソッドの候補が ${c.alternatives} 個あり、このメソッドが動くとは限りません。`,
          }) : null,
          el('span', { class: 'muted def-path', text: `${c.path.split('/').pop()}:${c.line}` }))));
    }
    if (!callers.length) items.push(el('li', { class: 'muted', text: '呼び出し元は見つかりません。' }));
    else if (res.callerCount > callers.length) {
      items.push(el('li', { class: 'muted', text: `ほかに ${res.callerCount - callers.length} 件あります（${callers.length} 件まで表示します）。` }));
    }
  }
  if (!items.length) {
    items.push(el('li', {
      class: 'muted',
      text: decls.length
        ? 'メソッドやクラスの定義は見つかりません。変数なら、「このファイルで出てくる行」の一覧で「宣言」の印の付いた行を見てください。'
        : '定義は見つかりません。',
    }));
  }
  list.replaceChildren(...items);
  if (!jump) return;
  const stmts = defs.filter((d) => d.kind === 'statement');
  const others = defs.filter((d) => d.kind !== 'statement');
  if (res.declared) {
    // 宣言の名前では、文が 1 つならその文、ほかに候補が 1 つだけならそこへ移る
    const places = [...others, ...callers];
    if (stmts.length === 1) openStatement(stmts[0].idx);
    else if (!stmts.length && places.length === 1) showSource({ path: places[0].path, line: places[0].line });
    else if (stmts.length || places.length) toast('下の一覧から選んでください。');
    else toast(`「${name}」の呼び出し元は見つかりません。`, true);
    return;
  }
  if (stmts.length === 1) openStatement(stmts[0].idx);
  else if (others.length === 1) showSource({ path: others[0].path, line: others[0].line });
  else if (defs.length > 1) toast(`定義の候補が ${Math.max(defs.length, res.definitionCount || 0)} 個あります。下の一覧から選んでください。`);
  else if (decls.length) gotoSourceLine(nearestDecl(ui.src, decls, name, line).line, h.word);
  else toast(`「${name}」の定義は見つかりません。`, true);
}

const DEF_KIND_LABEL = { type: '型', method: 'メソッド', super: '親', override: '子' };
const DEF_KIND_TIP = {
  super: '親クラスかインターフェースの、このメソッドが上書きしたメソッドです。',
  override: '子クラスや実装したクラスの、このメソッドを上書きしたメソッドです。',
};

/**
 * line 行の name から見える宣言のうち、いちばん内側のブロックのもの（引数やローカル変数は、フィールドより優先）。
 * 見える宣言が無ければ、line 行より前で最も近い宣言
 */
function nearestDecl(r, decls, name, line) {
  const above = decls.filter((u) => u.line < line);
  const fallback = above.length ? above[above.length - 1] : decls[0];
  if (r.lang !== 'java') return fallback;
  const at = wordUses(r, name).find((u) => u.line === line);
  if (!at) return fallback;
  let best = null;
  let bestScope = null;
  for (const d of decls) {
    const scope = declScope(r, d.s);
    if (scope[0] <= at.s && at.s <= scope[1] && (!bestScope || scope[0] >= bestScope[0])) {
      best = d;
      bestScope = scope;
    }
  }
  return best || fallback;
}

/** ソースの波かっこと丸かっこの位置（文字列とコメントの中は除く）と、波かっこのブロック [開き, 閉じ] */
function brackets(r) {
  if (r.brackets) return r.brackets;
  const events = [];
  for (const t of r.tokens) {
    if (t.c !== '') continue;
    for (let i = t.s; i < t.e; i++) {
      const ch = r.text[i];
      if (ch === '{' || ch === '}' || ch === '(' || ch === ')') events.push([i, ch]);
    }
  }
  const blocks = [];
  const open = [];
  for (const [i, ch] of events) {
    if (ch === '{') open.push(i);
    else if (ch === '}' && open.length) blocks.push([open.pop(), i]);
  }
  blocks.sort((a, b) => a[0] - b[0]);
  r.brackets = { events, blocks };
  return r.brackets;
}

/**
 * offset に宣言した名前が見える範囲 [開き, 閉じ]。丸かっこの中の宣言（メソッドの引数、for や catch の変数）は、
 * そのあとのブロック。ほかは、宣言を囲むいちばん内側のブロック
 */
function declScope(r, offset) {
  const { events, blocks } = brackets(r);
  let paren = 0;
  for (const [i, ch] of events) {
    if (i >= offset) break;
    if (ch === '(') paren++;
    else if (ch === ')') paren = Math.max(0, paren - 1);
  }
  if (paren > 0) {
    const next = blocks.find(([s]) => s > offset);
    if (next) return next;
  }
  let best = [0, r.text.length];
  for (const b of blocks) {
    if (b[0] < offset && offset < b[1] && b[0] >= best[0]) best = b;
  }
  return best;
}

/** 文を一覧で選び、SQL のタブに表示する */
function openStatement(idx) {
  select(idx, true);
}

/** 同じファイルの line 行に移る（履歴に積む）。word は、その行に出てくる語 */
function gotoSourceLine(line, word) {
  if (!ui.src) return;
  showSource({ path: ui.src.path, line }, word && { name: word.name, line });
}

/** ソースの語を押したときの処理。押した語に色を付ける。Ctrl を押していれば、定義に移る */
function sourceClick(e) {
  if (!ui.src || e.button !== 0) return;
  const sel = window.getSelection();
  if (sel && !sel.isCollapsed) return;
  const ln = e.target.closest && e.target.closest('.line.stmt-call > .ln');
  if (ln) {
    openStatementCall(Number(ln.textContent), e.clientX, e.clientY);
    return;
  }
  const word = wordAtPoint(e.clientX, e.clientY);
  if (!word) return;
  selectWord(word, e.ctrlKey || e.metaKey);
}

/** 画面の位置にある語と、その行。語が無ければ null */
function wordAtPoint(x, y, container = $('source-code')) {
  let node;
  let offset;
  if (document.caretPositionFromPoint) {
    const p = document.caretPositionFromPoint(x, y);
    if (!p) return null;
    node = p.offsetNode;
    offset = p.offset;
  } else if (document.caretRangeFromPoint) {
    const r = document.caretRangeFromPoint(x, y);
    if (!r) return null;
    node = r.startContainer;
    offset = r.startOffset;
  }
  if (!node || node.nodeType !== Node.TEXT_NODE) return null;
  const lineEl = node.parentElement.closest('.line');
  if (!lineEl || !container.contains(lineEl) || node.parentElement.closest('.ln')) return null;
  const text = node.textContent;
  let s = offset;
  let e = offset;
  while (s > 0 && IDENT_CHAR.test(text[s - 1])) s--;
  while (e < text.length && IDENT_CHAR.test(text[e])) e++;
  const name = text.slice(s, e);
  if (!name || /^\p{N}/u.test(name)) return null;
  // 行の右の空いた所を押したときも、行の最後の文字の位置が返るので、語の上を押したときだけ語とする
  const range = document.createRange();
  range.setStart(node, s);
  range.setEnd(node, e);
  const onWord = [...range.getClientRects()].some((rc) => x >= rc.left - 1 && x <= rc.right + 1 && y >= rc.top - 1 && y <= rc.bottom + 1);
  if (!onWord) return null;
  return { name, line: Number(lineEl.querySelector('.ln').textContent) };
}

/** 語を選ぶ。同じ場所の履歴に語を覚え、色付けし直す */
function selectWord(word, jump) {
  const h = ui.srcHist[ui.srcPos];
  if (!h) return;
  const same = h.word && h.word.name === word.name && h.word.line === word.line;
  if (!same) {
    saveSourceScroll();
    h.word = word;
    h.defs = null;
    renderSource(ui.src, h);
  }
  if (jump) renderDefinitions(h, true);
}

/** 語の色付けをやめる */
function clearWord() {
  const h = ui.srcHist[ui.srcPos];
  if (!h || !h.word) return;
  saveSourceScroll();
  h.word = null;
  h.defs = null;
  renderSource(ui.src, h);
}

/** ソースのタブに表示しているファイルを、エディタで開く。語を選んでいれば、その行を開く */
async function openSourceInEditor() {
  const h = ui.srcHist[ui.srcPos];
  if (!h) return;
  try {
    await api('open', { path: h.path, line: h.word ? h.word.line : h.line, gen: ui.generation }, 'POST');
    toast('ファイルを開きました');
  } catch (e) {
    toast(e.status === 409 ? '読み込み直したので、選び直してください。' : e.message, true);
  }
}

/** ソースのタブのキー操作。Alt+← と Alt+→ で戻る・進む、F12 で定義に移る、Esc で語の色付けをやめる */
function sourceKeydown(e) {
  if (ui.pane !== 'source' || $('source-pane').hidden) return;
  const open = document.querySelector('dialog[open]');
  if (open && open.id !== 'viewer-dialog') return;
  if (e.target.closest && e.target.closest('input, textarea, select')) return;
  if (e.altKey && e.key === 'ArrowLeft') {
    e.preventDefault();
    moveSourceHistory(-1);
  } else if (e.altKey && e.key === 'ArrowRight') {
    e.preventDefault();
    moveSourceHistory(1);
  } else if (e.key === 'F12') {
    const h = ui.srcHist[ui.srcPos];
    if (h && h.word) {
      e.preventDefault();
      renderDefinitions(h, true);
    }
  } else if (e.key === 'Escape') {
    // 大きく表示しているときと 1 つずつ表示しているときは、語に色を付けていれば色付けだけをやめ、付けていなければ一覧に戻る
    const h = ui.srcHist[ui.srcPos];
    if ((open || document.body.classList.contains('layout-one')) && h && h.word) e.preventDefault();
    clearWord();
  }
}

// ---------------------------------------------------------------- 大きく表示する

/** 右の欄（SQL、呼び出しの流れ、ソースのタブ）を、手前のダイアログに移して大きく表示する。閉じると元の場所に戻す */
function openViewer() {
  const d = $('viewer-dialog');
  if (d.open) return;
  // 1 つずつ表示しているときは、詳細がすでに画面いっぱいに出る
  if (document.body.classList.contains('layout-one')) {
    showSide('detail');
    return;
  }
  hideTip();
  closeMenu();
  $('viewer-host').append($('detail-pane'));
  d.showModal();
  renderViewerToggle();
  const focus = ui.pane === 'source' ? $('source-code') : ui.pane === 'flow' ? $('flow-body') : $('code');
  focus.focus({ preventScroll: true });
}

function renderViewerToggle() {
  const open = $('viewer-dialog').open;
  const b = $('viewer-toggle');
  b.replaceChildren(icon(open ? 'close' : 'expand'));
  b.setAttribute('aria-label', open ? '大きな表示を閉じる' : '詳細を大きく表示');
  b.dataset.tip = open ? '大きな表示を閉じる（Esc）' : '詳細を大きく表示';
}

/** 大きな表示を閉じて、一覧が見えるようにする */
function closeViewer() {
  const d = $('viewer-dialog');
  if (d.open) d.close();
  showSide('list');
}

// ---------------------------------------------------------------- 画面の並べ方

const LAYOUT_LABEL = { h: '左右', v: '上下', one: '1 つずつ' };
// ファイルの一覧を手前に重ねて出す幅。app.css の狭い画面の指定と同じ幅にする
const NARROW = window.matchMedia('(max-width: 900px)');

/** 選んだ並べ方: auto（画面の大きさに合わせる） | h（左右） | v（上下） | one（1 つずつ） */
function layoutMode() {
  const saved = localStorage.getItem('layoutMode');
  if (saved === 'auto' || LAYOUT_LABEL[saved]) return saved;
  // 前の版は選んでいなくても「左右」を保存していたので、「上下」だけを選んだものとして引き継ぐ
  return localStorage.getItem('layout') === 'v' ? 'v' : 'auto';
}

/** 画面の大きさに合う並べ方。幅が足りれば左右、足りなければ上下にし、高さも足りなければ 1 つずつ表示する */
function autoLayout() {
  if (window.innerWidth >= 1000) return 'h';
  return window.innerHeight >= 760 ? 'v' : 'one';
}

function applyLayout() {
  const mode = layoutMode();
  const layout = mode === 'auto' ? autoLayout() : mode;
  // 1 つずつの表示では「大きく表示」を使わないので、開いたまま切り替わったら閉じて、詳細を表示したままにする
  const viewing = layout === 'one' && $('viewer-dialog').open;
  if (viewing) $('viewer-dialog').close();
  document.body.classList.toggle('layout-v', layout === 'v');
  document.body.classList.toggle('layout-one', layout === 'one');
  if (viewing) showSide('detail');
  $('splitter').setAttribute('aria-orientation', layout === 'v' ? 'horizontal' : 'vertical');
  for (const b of $('layout-modes').querySelectorAll('button')) {
    b.setAttribute('aria-checked', String(b.dataset.layout === mode));
  }
  $('layout-now').textContent = mode === 'auto' ? `画面の大きさに合わせます（いまは「${LAYOUT_LABEL[layout]}」）` : '';
  if (!NARROW.matches) ui.filesDrawer = false;
  renderFilesShown();
  renderOptionsShown();
}

/** 1 つずつ表示しているときに、一覧（list）と詳細（detail）のどちらを表示するか。両方が見えているときは何も変わらない */
function showSide(side) {
  if (side === 'detail' && ui.filesDrawer) setFilesShown(false);
  const body = document.body.classList;
  if (body.contains('side-detail') === (side === 'detail')) return;
  const focused = document.activeElement;
  body.toggle('side-detail', side === 'detail');
  if (!body.contains('layout-one')) return;
  hideTip();
  if (side === 'list') scrollSelectedIntoView();
  // 隠した側にあったフォーカスを、表示した側に移す
  const hidden = side === 'detail' ? $('results-pane') : $('detail-pane');
  if (hidden.contains(focused)) (side === 'detail' ? $('back-to-list') : $('results')).focus({ preventScroll: true });
}

/** 検索の指定の行（探し方、種類、書き方）を表示するか。選んでいなければ、狭い画面か低い画面でだけ隠す */
function optionsShown() {
  const saved = localStorage.getItem('optionsShown');
  return saved === null ? !NARROW.matches && window.innerHeight >= 600 : saved === '1';
}

function setOptionsShown(shown) {
  localStorage.setItem('optionsShown', shown ? '1' : '0');
  renderOptionsShown();
}

function renderOptionsShown() {
  const shown = optionsShown();
  $('options').hidden = !shown;
  $('options-btn').setAttribute('aria-expanded', String(shown));
  $('lm-options').checked = shown;
  renderOptionsSummary();
}

/** 検索の指定の行を隠しているあいだ、既定から変えた指定を書く。書かないと、絞り込んでいることに気づけない */
function renderOptionsSummary() {
  const b = $('options-summary');
  const text = historyDetail(new URLSearchParams(searchHash()), NaN);
  b.textContent = text;
  b.title = `検索の指定: ${text}\n押すと、指定の行を表示します。`;
  b.hidden = !text || optionsShown();
}

function openLayoutMenu() {
  const menu = $('layout-menu');
  hideTip();
  menu.hidden = false;
  $('layout-btn').setAttribute('aria-expanded', 'true');
  const r = $('layout-btn').getBoundingClientRect();
  menu.style.top = `${r.bottom + 4}px`;
  menu.style.left = `${Math.max(4, Math.min(r.right - menu.offsetWidth, window.innerWidth - menu.offsetWidth - 4))}px`;
  menu.querySelector('[aria-checked="true"]').focus();
}

function closeLayoutMenu() {
  const menu = $('layout-menu');
  if (menu.hidden) return;
  const focused = menu.contains(document.activeElement);
  menu.hidden = true;
  $('layout-btn').setAttribute('aria-expanded', 'false');
  if (focused) $('layout-btn').focus();
}

function initLayout() {
  applyLayout();
  window.addEventListener('resize', () => { closeLayoutMenu(); applyLayout(); });
  $('layout-btn').addEventListener('click', () => ($('layout-menu').hidden ? openLayoutMenu() : closeLayoutMenu()));
  document.addEventListener('pointerdown', (e) => {
    if (!$('layout-menu').contains(e.target) && !$('layout-btn').contains(e.target)) closeLayoutMenu();
  }, true);
  for (const b of $('layout-modes').querySelectorAll('button')) {
    b.addEventListener('click', () => { localStorage.setItem('layoutMode', b.dataset.layout); applyLayout(); });
  }
  $('lm-files').addEventListener('change', (e) => setFilesShown(e.target.checked));
  $('lm-options').addEventListener('change', (e) => setOptionsShown(e.target.checked));
  $('layout-reset').addEventListener('click', () => {
    resetSize('filesWidth', '--files-w');
    resetSize('resultsWidth', '--results-w');
    resetSize('resultsHeight', '--results-h');
    localStorage.removeItem('wordPanelHeight');
    $('source-pane').style.removeProperty('--word-h');
    setResultsWide(false);
  });
  $('options-btn').addEventListener('click', () => setOptionsShown(!optionsShown()));
  $('options-summary').addEventListener('click', () => { setOptionsShown(true); $('options-btn').focus(); });
  $('back-to-list').addEventListener('click', () => showSide('list'));
  document.addEventListener('keydown', escapeLayout);
}

/** Esc で、手前に出ているものから順に、並べ方を選ぶ欄、重ねて出したファイルの一覧、1 つずつの表示の詳細を閉じる */
function escapeLayout(e) {
  if (e.key !== 'Escape' || e.defaultPrevented || document.querySelector('dialog[open]')) return;
  if (!$('layout-menu').hidden) closeLayoutMenu();
  else if (ui.filesDrawer) setFilesShown(false);
  else if (document.body.classList.contains('layout-one') && document.body.classList.contains('side-detail')
    && !e.target.closest('input, textarea, select')) showSide('list');
  else return;
  e.preventDefault();
}

function initViewer() {
  renderViewerToggle();
  $('viewer-toggle').addEventListener('click', () => ($('viewer-dialog').open ? closeViewer() : openViewer()));
  $('viewer-dialog').addEventListener('close', () => {
    hideTip();
    closeMenu();
    $('splitter').after($('detail-pane'));
    renderViewerToggle();
  });
}

// ---------------------------------------------------------------- 右クリックのメニューと、画面の下の操作の案内

// 押せる要素には、el の act 属性で「何の要素か」（テーブル、列、文など）を付けておく。
// 右クリックすると、その種類に合わせた操作をメニューに並べる。act.click は左クリックでする操作の id で、
// メニューではその項目を太字にし、「クリック」と添える。マウスを乗せると、画面の下の帯に操作を書く。
// act.menu は、左クリックでも同じメニューを出す要素に付ける。
const SEP = 'sep';

/** 要素から上にたどって、最初に見つかった操作の対象 */
function actOf(node) {
  for (let n = node instanceof Element ? node : node && node.parentElement; n; n = n.parentElement) {
    if (n.actTarget) return { el: n, act: n.actTarget };
  }
  return null;
}

/** 左クリックでする操作の対象。押した要素に左クリックの操作が無ければ、外側の要素（文の行など）の操作 */
function clickActOf(node) {
  for (let found = actOf(node); found; found = actOf(found.el.parentElement)) {
    if (found.act.click) return found;
  }
  return null;
}

/** 操作の対象のメニュー: { title, items }。items の各項目は { id, label, ex, key, run } か SEP */
function actMenu(a) {
  let menu;
  switch (a.kind) {
    case 'table': menu = tableMenu(a); break;
    case 'col': menu = columnMenu(a); break;
    case 'statement': menu = statementMenu(a); break;
    case 'caller': menu = callerMenu(a); break;
    case 'method': menu = methodMenu(a); break;
    case 'loc': menu = locMenu(a); break;
    case 'file': menu = fileMenu(a); break;
    case 'folder': menu = folderMenu(a); break;
    case 'word': menu = wordMenu(a); break;
    case 'var': menu = varMenu(a); break;
    case 'site': menu = siteMenu(a); break;
    default: return null;
  }
  for (const it of menu.items) {
    if (it !== SEP && it && it.id && it.id === a.click) {
      it.primary = true;
      it.key = it.key || 'クリック';
    }
  }
  return menu;
}

function tableMenu(a) {
  const n = a.name;
  return {
    title: `テーブル ${n}`,
    items: [
      { id: 'table', label: 'このテーブルを使う文に絞り込む', ex: `table:${n}`, run: () => addFilter('table', n) },
      ...OPS.map(([, label, kind]) => ({
        id: kind, label: `${opsTitle(label)}文に絞り込む`, ex: `${kind}:${n}`, run: () => addFilter(kind, n),
      })),
      { label: 'このテーブルを使う文を除く', ex: `-table:${n}`, run: () => addFilter('table', n, true) },
      SEP,
      { label: 'このテーブルの列の使われ方を見る', run: () => showColumnsOfTable(n) },
      { label: 'テーブル（CRUD）の表で見る', run: () => showTableRow(n) },
      SEP,
      { label: 'テーブル名をコピー', run: () => copyText(n, 'テーブル名') },
    ],
  };
}

function columnMenu(a) {
  const v = columnFilterValue(a.name);
  const clauses = CLAUSES.filter(([k, , kind]) => kind && (!a.clauses || a.clauses.includes(k)));
  return {
    title: `列 ${a.name}`,
    items: [
      { id: 'col', label: 'この列を使う文に絞り込む', ex: `col:${v}`, run: () => addFilter('col', v) },
      ...clauses.map(([k, label, kind]) => ({
        id: kind, label: `${withParticle(COLUMN_CLAUSE_NAMES[k] || label, 'に')}書いた文に絞り込む`, ex: `${kind}:${v}`,
        run: () => addFilter(kind, v),
      })),
      { label: 'この列を使う文を除く', ex: `-col:${v}`, run: () => addFilter('col', v, true) },
      SEP,
      { label: '列の使われ方の表で見る', run: () => showColumnRow(a.name) },
      SEP,
      { label: '列名をコピー', run: () => copyText(a.name, '列名') },
    ],
  };
}

function statementMenu(a) {
  const path = a.path && normPath(a.path);
  const shown = a.idx === ui.selectedIdx && ui.detail;
  return {
    title: a.fullId ? `文 ${shortStatementId(a.fullId)}` : '文',
    items: [
      { id: 'show', label: 'この文の SQL を表示する', run: () => showStatement(a.idx, 'sql') },
      { label: 'ファイルの全体を「SQL」のタブに表示する', run: () => showStatement(a.idx, 'file') },
      { label: 'ファイルの全体を大きく表示する', run: () => { showStatement(a.idx, 'file'); openViewer(); } },
      { label: 'ファイルをエディタで開く', key: a.inList ? 'ダブルクリック' : null, run: () => openInEditor({ idx: a.idx }) },
      { label: 'エクスプローラーで表示する', run: () => revealStatement(a.idx) },
      SEP,
      path ? { label: 'このファイルの文に絞り込む', ex: `file:${path}`, run: () => addFilter('file', path) } : null,
      SEP,
      a.fullId ? { label: 'namespace.id をコピー', run: () => copyText(a.fullId, 'namespace.id ') } : null,
      shown ? { label: '表示している SQL をコピー', run: () => copyShownCode() } : null,
    ],
  };
}

function callerMenu(a) {
  return {
    title: `呼び出し元 ${a.method}`,
    items: [
      { id: 'show', label: 'ソースのタブで、この行を表示する', run: () => showSource(a.target) },
      { label: 'この行を大きく表示する', run: () => showSource(a.target).then(openViewer) },
      { label: 'エディタで、この行を開く', run: () => openInEditor(a.target) },
      SEP,
      { label: 'メソッド名をコピー', run: () => copyText(a.method, 'メソッド名') },
      { label: 'パスと行をコピー', run: () => copyText(`${a.path}:${a.line}`, 'パスと行') },
    ],
  };
}

function methodMenu(a) {
  return {
    title: `メソッド ${a.name}`,
    items: [
      { id: 'show', label: 'ソースのタブで、このメソッドを表示する', run: () => showSource({ method: a.id, line: a.line || '' }) },
      { label: 'このメソッドを大きく表示する', run: () => showSource({ method: a.id, line: a.line || '' }).then(openViewer) },
      { label: 'エディタで、このメソッドを開く', run: () => openInEditor({ method: a.id, line: a.line || '' }) },
      SEP,
      { label: 'メソッド名をコピー', run: () => copyText(a.name, 'メソッド名') },
      { label: 'パスと行をコピー', run: () => copyText(`${a.path}:${a.line}`, 'パスと行') },
    ],
  };
}

function varMenu(a) {
  const name = '${' + a.name + '}';
  return {
    title: `変数 ${name}`,
    items: [
      { id: 'show', label: '詳細の欄で、呼び出し元ごとの値を表示する', run: () => revealVariable(a.idx, a.name) },
      SEP,
      a.values.length ? { label: '値をコピー', run: () => copyText(a.values.join('\n'), '値') } : null,
      { label: '名前をコピー', run: () => copyText(name, '名前') },
    ].filter(Boolean),
  };
}

function siteMenu(a) {
  const s = a.site;
  const items = locMenu(a).items;
  const extra = [];
  if (s.values.length) {
    extra.push({ label: '値をコピー', run: () => copyText(s.values.join('\n'), '値') });
    if (s.originPath) extra.push({ label: '値を書いた所を表示する', run: () => showSource({ path: s.originPath, line: s.originLine }) });
  }
  if (s.expr) extra.push({ label: '渡している式をコピー', run: () => copyText(s.expr, '式') });
  return { title: `${s.method} が渡す値`, items: [...items, ...extra] };
}

function locMenu(a) {
  return {
    title: `${a.path.split('/').pop()}:${a.line}`,
    items: [
      { id: 'show', label: 'ソースのタブで、この行を表示する', run: a.show || (() => showSource({ path: a.path, line: a.line })) },
      { label: 'この行を大きく表示する', run: () => showSource({ path: a.path, line: a.line }).then(openViewer) },
      { label: 'エディタで、この行を開く', run: () => openInEditor({ path: a.path, line: a.line }) },
      SEP,
      { label: 'パスと行をコピー', run: () => copyText(`${a.path}:${a.line}`, 'パスと行') },
    ],
  };
}

function fileMenu(a) {
  if (!a.sql) {
    return {
      title: `ファイル ${a.path.split('/').pop()}`,
      items: [
        { id: 'show', label: 'ファイルを「ソース」のタブに表示する', run: () => showSource({ path: a.path, line: 1 }) },
        { label: 'ファイルを大きく表示する', run: () => showSource({ path: a.path, line: 1 }).then(openViewer) },
        { label: 'エディタで開く', run: () => openInEditor({ path: a.path, line: 1 }) },
        SEP,
        { label: 'パスをコピー', run: () => copyText(a.path, 'パス') },
      ],
    };
  }
  return {
    title: `ファイル ${a.path.split('/').pop()}`,
    items: [
      { id: 'show', label: 'ファイルの全体を「SQL」のタブに表示する', run: () => showFile(a.path) },
      { label: 'ファイルの全体を大きく表示する', run: () => showFile(a.path).then(openViewer) },
      { label: 'ファイルを「ソース」のタブに表示する', run: () => showSource({ path: a.path, line: 1 }) },
      { label: 'エディタで開く', run: () => openInEditor({ path: a.path, line: 1 }) },
      SEP,
      { id: 'filter', label: 'このファイルの文に絞り込む', ex: `file:${a.path}`, run: () => addFilter('file', a.path) },
      { label: 'このファイルの文を除く', ex: `-file:${a.path}`, run: () => addFilter('file', a.path, true) },
      SEP,
      { label: 'パスをコピー', run: () => copyText(a.path, 'パス') },
    ],
  };
}

function folderMenu(a) {
  return {
    title: `フォルダ ${a.path}`,
    items: [
      { id: 'toggle', label: a.open ? 'フォルダを閉じる' : 'フォルダを開く', run: a.toggle },
      SEP,
      { id: 'filter', label: 'このフォルダの下の文に絞り込む', ex: `file:${a.path}`, run: () => addFilter('file', a.path) },
      { label: 'このフォルダの下の文を除く', ex: `-file:${a.path}`, run: () => addFilter('file', a.path, true) },
      SEP,
      { label: 'パスをコピー', run: () => copyText(a.path, 'パス') },
    ],
  };
}

/** ソースのタブのコードの語 */
function wordMenu(a) {
  const word = { name: a.name, line: a.line };
  const calls = ui.src && ui.src.path === a.path ? (ui.src.statementCalls || []).filter((c) => c.line === a.line) : [];
  return {
    title: `「${a.name}」（${a.line} 行）`,
    items: [
      { id: 'mark', label: 'この語に色を付けて、出てくる行を並べる', run: () => selectWord(word, false) },
      { label: '定義に移る', key: 'Ctrl+クリック', run: () => selectWord(word, true) },
      { label: 'エディタで、この行を開く', run: () => openInEditor({ path: a.path, line: a.line }) },
      ...(calls.length ? [SEP] : []),
      ...calls.map((c) => ({ label: `この行で呼んでいる ${c.label} の SQL を表示する`, run: () => openStatement(c.idx) })),
      SEP,
      { label: 'この語を含む文を検索する', ex: a.name, run: () => addTerm(a.name) },
      { label: 'この語をコピー', run: () => copyText(a.name, '語') },
    ],
  };
}

/** SQL のタブのコードの語。詳細のテーブルや列の名前なら、そのテーブルや列のメニューにする */
function sqlWordMenu(name) {
  const lower = name.toLowerCase();
  const a = ui.detail && ui.detail.analysis;
  const tail = [
    { label: 'この語を含む文を検索する', ex: name, run: () => addTerm(name) },
    { label: 'この語をコピー', run: () => copyText(name, '語') },
  ];
  const table = a && a.tables.find((t) => t.name.toLowerCase() === lower || t.name.toLowerCase().endsWith('.' + lower));
  if (table) {
    const m = tableMenu({ name: table.name });
    m.items.push(SEP, ...tail);
    return m;
  }
  const cols = a ? a.columns.filter((c) => c.name.toLowerCase().endsWith('.' + lower)) : [];
  if (cols.length === 1) {
    const m = columnMenu({ name: cols[0].name, clauses: cols[0].clauses });
    m.items.push(SEP, ...tail);
    return m;
  }
  // 同じ名前の列が 2 つ以上のテーブルにあるときは、どの列かを選べるようにする
  const items = cols.map((c) => ({
    label: `${c.name} を使う文に絞り込む`, ex: `col:${columnFilterValue(c.name)}`,
    run: () => addFilter('col', columnFilterValue(c.name)),
  }));
  return { title: `「${name}」`, items: items.length ? [...items, SEP, ...tail] : tail };
}

function selectionMenu(text) {
  const short = text.length > 24 ? text.slice(0, 24) + '…' : text;
  return {
    title: `選んだ文字「${short.replace(/\s+/g, ' ')}」`,
    items: [
      { label: 'コピー', key: 'Ctrl+C', run: () => copyText(text, '選んだ文字') },
      text.length <= 200 ? { label: 'この文字を含む文を検索する', run: () => addTerm(text.replace(/\s+/g, ' ')) } : null,
    ],
  };
}

// ---- メニューから呼ぶ操作

function showStatement(idx, view) {
  ui.view = view;
  select(idx, true);
}

function showColumnsOfTable(name) {
  closeViewer();
  $('colview-table').value = name;
  $('colview-filter').value = '';
  setListView('columns');
  loadColumns();
}

function showColumnRow(name) {
  closeViewer();
  $('colview-table').value = '';
  $('colview-filter').value = name;
  setListView('columns');
  loadColumns();
}

function showTableRow(name) {
  closeViewer();
  $('crud-filter').value = name;
  setListView('tables');
  loadTables();
}

async function openInEditor(params) {
  try {
    await api('open', { ...params, gen: ui.generation }, 'POST');
    toast('ファイルを開きました');
  } catch (e) {
    toast(e.status === 409 ? '読み込み直したので、選び直してください。' : e.message, true);
  }
}

async function revealStatement(idx) {
  try {
    await api('reveal', { idx, gen: ui.generation }, 'POST');
  } catch (e) {
    toast(e.message, true);
  }
}

function copyShownCode() {
  const t = currentText();
  if (t) copyText(t.text, ui.view === 'sql' ? 'SQL ' : 'ソース');
}

// ---- メニューの表示

const ctxMenu = el('div', { id: 'ctx-menu', class: 'ctx-menu', role: 'menu', hidden: '' });
let ctxReturnFocus = null;

function openMenu(menu, x, y) {
  hideTip();
  const rows = [];
  if (menu.title) rows.push(el('div', { class: 'ctx-title', text: menu.title }));
  for (const it of menu.items) {
    if (!it) continue;
    if (it === SEP) {
      // 区切りを続けたり、先頭や最後に置いたりしない
      if (rows.length && !rows[rows.length - 1].classList.contains('ctx-sep')
        && !rows[rows.length - 1].classList.contains('ctx-title')) {
        rows.push(el('div', { class: 'ctx-sep', role: 'separator' }));
      }
      continue;
    }
    const row = el('button', {
      type: 'button', role: 'menuitem', tabindex: '-1', class: 'ctx-item' + (it.primary ? ' primary' : ''),
      onclick: () => { closeMenu(); it.run(); },
    }, el('span', { class: 'ctx-label', text: it.label }),
    it.ex ? el('code', { class: 'ctx-ex', text: it.ex }) : el('span'),
    it.key ? el('span', { class: 'ctx-key', text: it.key }) : el('span'));
    // Delete キーで消せる項目（検索の履歴）
    if (it.remove) row.removeItem = it.remove;
    rows.push(row);
  }
  while (rows.length && rows[rows.length - 1].classList.contains('ctx-sep')) rows.pop();
  if (!rows.some((r) => r.classList.contains('ctx-item'))) return;
  ctxReturnFocus = document.activeElement;
  ctxMenu.replaceChildren(...rows);
  // モーダルのダイアログは一番手前に出るので、大きく表示しているときは、ダイアログの中に置く
  const host = document.querySelector('dialog[open]') || document.body;
  if (ctxMenu.parentNode !== host) host.append(ctxMenu);
  ctxMenu.hidden = false;
  ctxMenu.style.left = '0px';
  ctxMenu.style.top = '0px';
  const w = ctxMenu.offsetWidth;
  const h = ctxMenu.offsetHeight;
  const margin = 4;
  ctxMenu.style.left = `${Math.max(margin, Math.min(x, window.innerWidth - w - margin))}px`;
  // 下に入りきらなければ、押した所の上に出す
  ctxMenu.style.top = `${y + h > window.innerHeight - margin ? Math.max(margin, y - h) : y}px`;
  ctxMenu.querySelector('.ctx-item').focus();
}

/** 要素のすぐ下に、操作の対象 act のメニューを出す */
function openMenuUnder(node, act) {
  const r = node.getBoundingClientRect();
  openMenu(actMenu(act), r.left, r.bottom + 2);
}

function closeMenu() {
  if (ctxMenu.hidden) return;
  const hadFocus = ctxMenu.contains(document.activeElement);
  ctxMenu.hidden = true;
  if (hadFocus && ctxReturnFocus && ctxReturnFocus.isConnected) ctxReturnFocus.focus({ preventScroll: true });
  ctxReturnFocus = null;
}

function menuKeydown(e) {
  const items = [...ctxMenu.querySelectorAll('.ctx-item')];
  const i = items.indexOf(document.activeElement);
  let next = null;
  switch (e.key) {
    case 'ArrowDown': next = items[(i + 1) % items.length]; break;
    case 'ArrowUp': next = items[(i - 1 + items.length) % items.length]; break;
    case 'Home': next = items[0]; break;
    case 'End': next = items[items.length - 1]; break;
    case 'Escape': case 'Tab': closeMenu(); break;
    case 'Delete':
      if (i >= 0 && items[i].removeItem) items[i].removeItem();
      break;
    default: return;
  }
  e.preventDefault();
  e.stopPropagation();
  if (next) next.focus();
}

/** 右クリックした所（キーボードで開いたときはフォーカスのある要素）のメニュー。無ければ null */
function menuAt(node, x, y, kb) {
  // 選んだ文字があり、その上で右クリックしたら、選んだ文字の操作を先に並べる
  const sel = window.getSelection();
  const selected = sel && !sel.isCollapsed && sel.containsNode(node, true) ? sel.toString().trim() : '';
  const target = node;
  let menu = null;
  const src = $('source-code');
  const code = $('code');
  if (src.contains(target)) {
    const h = ui.srcHist[ui.srcPos];
    const word = kb ? h && h.word : wordAtPoint(x, y, src);
    if (word && ui.src) menu = actMenu({ kind: 'word', name: word.name, line: word.line, path: ui.src.path, click: 'mark' });
  } else if (code.contains(target)) {
    const word = kb ? null : wordAtPoint(x, y, code);
    if (word) menu = sqlWordMenu(word.name);
  } else {
    const found = actOf(target);
    if (found) menu = actMenu(found.act);
  }
  if (!selected) return menu;
  const s = selectionMenu(selected);
  if (menu) s.items.push(SEP, ...menu.items);
  return s;
}

function pointInside(x, y, node) {
  if (!(node instanceof Element)) return false;
  const r = node.getBoundingClientRect();
  return (x || y) && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom;
}

/** 入力欄とダイアログ（大きく表示しているときを除く）では、ブラウザのメニューを出す */
function nativeMenuArea(node) {
  return !(node instanceof Element) || !!node.closest('input, textarea, select, dialog:not(#viewer-dialog), #ctx-menu');
}

let keyMenuAt = 0;

function onContextMenu(e) {
  // キーボードでメニューを開いた直後に、ブラウザが送ってくる contextmenu は、ブラウザのメニューを出さずに捨てる
  if (Date.now() - keyMenuAt < 1000) {
    e.preventDefault();
    return;
  }
  // Shift を押しながら右クリックすると、ブラウザのメニューを出す
  if (e.shiftKey || nativeMenuArea(e.target)) return;
  const kb = !pointInside(e.clientX, e.clientY, e.target);
  if (kb) {
    if (openKeyMenu()) e.preventDefault();
    return;
  }
  const menu = menuAt(e.target, e.clientX, e.clientY, false);
  if (!menu) return;
  e.preventDefault();
  openMenu(menu, e.clientX, e.clientY);
}

/** Shift+F10 とアプリケーションキーで、フォーカスのある所のメニューを出す。出したら true */
function openKeyMenu() {
  let target = document.activeElement;
  if (nativeMenuArea(target)) return false;
  // SQL の一覧では、選んでいる行のメニュー
  if (target === $('results')) target = $('results').querySelector('li.selected') || target;
  const menu = menuAt(target, 0, 0, true);
  if (!menu) return false;
  const r = target.getBoundingClientRect();
  openMenu(menu, r.left + 8, Math.min(r.bottom, window.innerHeight - 8));
  return true;
}

function menuKeyDown(e) {
  if (!((e.shiftKey && e.key === 'F10') || e.key === 'ContextMenu')) return;
  if (!ctxMenu.hidden) return;
  if (openKeyMenu()) {
    e.preventDefault();
    keyMenuAt = Date.now();
  }
}

// ---- 画面の下の帯の、操作の案内

/** マウスを乗せた所でできる操作の案内。何もできない所なら空 */
function actHintAt(node) {
  if (!(node instanceof Element)) return '';
  if ($('source-code').contains(node) && node.closest('.lc')) {
    return 'クリック: 語に色を付ける ／ Ctrl+クリック: 定義に移る ／ 右クリック: ほかの操作';
  }
  if ($('code').contains(node) && node.closest('.lc')) {
    return '右クリック: 語で検索、テーブルや列で絞り込み';
  }
  const found = actOf(node);
  if (!found) return '';
  if (found.act.menu) return `クリック: ${actMenu(found.act).title} のメニュー`;
  const parts = [];
  const clicked = clickActOf(node);
  const clickMenu = clicked && actMenu(clicked.act);
  const primary = clickMenu && clickMenu.items.find((it) => it && it !== SEP && it.primary);
  if (primary) parts.push(`クリック: ${primary.label}`);
  if (clicked && clicked.act.inList) parts.push('ダブルクリック: ファイルを開く');
  const menu = actMenu(found.act);
  parts.push(`右クリック: ${menu.title} のメニュー`);
  return parts.join(' ／ ');
}

let hintNode = null;
function updateActHint(node) {
  if (node === hintNode) return;
  hintNode = node;
  $('act-hint').textContent = actHintAt(node);
}

function initContextMenu() {
  document.addEventListener('contextmenu', onContextMenu);
  document.addEventListener('keydown', menuKeyDown);
  ctxMenu.addEventListener('keydown', menuKeydown);
  document.addEventListener('pointerdown', (e) => { if (!ctxMenu.contains(e.target)) closeMenu(); }, true);
  document.addEventListener('scroll', (e) => { if (!ctxMenu.contains(e.target)) closeMenu(); }, true);
  window.addEventListener('blur', closeMenu);
  window.addEventListener('resize', closeMenu);
  document.addEventListener('pointerover', (e) => { if (e.pointerType === 'mouse') updateActHint(e.target); });
  // マウスが画面の外に出たら、案内を消す（pointerleave は document では起きないので、html 要素で受ける）
  document.documentElement.addEventListener('pointerleave', () => updateActHint(null));
  // キーボードで移ったときも、フォーカスのある所の操作を案内する
  document.addEventListener('focusin', (e) => { if (!ctxMenu.contains(e.target)) updateActHint(e.target); });
}

// ---------------------------------------------------------------- ツールチップ（マウスを乗せたときだけ出す）

const tipEl = el('div', { id: 'tip', class: 'tip', role: 'tooltip', hidden: '' });
let tipTarget = null;
let tipTimer = null;

/** 説明の文。title は、ブラウザの標準のツールチップと二重に出ないように、data-tip に移す */
function tipText(target) {
  if (target.hasAttribute('title')) {
    const t = target.getAttribute('title');
    target.removeAttribute('title');
    // 画面を描き直すときに title を入れ直すことがあるので、空になったら前の説明も消す
    if (t) {
      target.dataset.tip = t;
      // 読み上げでは、これまでどおり説明として読む
      target.setAttribute('aria-description', t);
    } else {
      delete target.dataset.tip;
      target.removeAttribute('aria-description');
    }
  }
  return target.dataset.tip;
}

function showTip(target) {
  const text = tipText(target);
  if (!text || !target.isConnected) return;
  const parts = [];
  if (target.dataset.tipTitle) parts.push(el('strong', { class: 'tip-title', text: target.dataset.tipTitle }));
  parts.push(el('div', { class: 'tip-text', text }));
  if (target.dataset.tipEx) {
    parts.push(el('div', { class: 'tip-ex' }, el('span', { class: 'tip-ex-label', text: '例' }),
      el('code', { text: target.dataset.tipEx })));
    // 例だけでは何が起きるか分からないので、その例でどうなるかを例の下に書く
    if (target.dataset.tipResult) parts.push(el('div', { class: 'tip-ex-result', text: target.dataset.tipResult }));
  }
  tipEl.replaceChildren(...parts);
  // モーダルのダイアログは一番手前に出るので、ダイアログの中の要素の説明は、ダイアログの中に置く
  const host = target.closest('dialog[open]') || document.body;
  if (tipEl.parentNode !== host) host.append(tipEl);
  tipEl.hidden = false;
  // 前の位置のままだと、右端に寄って幅が縮んだ状態で測るので、左上に戻してから測る
  tipEl.style.left = '0px';
  tipEl.style.top = '0px';
  const r = target.getBoundingClientRect();
  const gap = 6;
  const margin = 8;
  const w = tipEl.offsetWidth;
  const h = tipEl.offsetHeight;
  const left = Math.max(margin, Math.min(r.left, window.innerWidth - w - margin));
  let top = r.bottom + gap;
  // 下に入りきらなければ、上に出す
  if (top + h > window.innerHeight - margin && r.top - gap - h > margin) top = r.top - gap - h;
  tipEl.style.left = `${left}px`;
  tipEl.style.top = `${top}px`;
}

function hideTip() {
  clearTimeout(tipTimer);
  tipTarget = null;
  tipEl.hidden = true;
}

function initTips() {
  document.body.append(tipEl);
  // マウスを乗せたときに出す。タッチやペンでは出さない
  document.addEventListener('pointerover', (e) => {
    if (e.pointerType !== 'mouse') return;
    const t = e.target.closest('[data-tip], [title]');
    if (t === tipTarget) return;
    hideTip();
    if (!t || !tipText(t)) return;
    tipTarget = t;
    tipTimer = setTimeout(() => { if (tipTarget === t) showTip(t); }, 450);
  });
  document.addEventListener('pointerout', (e) => {
    if (tipTarget && !(e.relatedTarget && tipTarget.contains(e.relatedTarget))) hideTip();
  });
  // キーボードでフォーカスを移したときにも出す（マウスで押したときのフォーカスでは出さない）
  document.addEventListener('focusin', (e) => {
    if (!(e.target instanceof Element) || !e.target.matches(':focus-visible')) return;
    const t = e.target.closest('[data-tip], [title]');
    if (t === tipTarget) return;
    hideTip();
    if (!t || !tipText(t)) return;
    tipTarget = t;
    tipTimer = setTimeout(() => { if (tipTarget === t) showTip(t); }, 450);
  });
  document.addEventListener('focusout', () => hideTip());
  document.addEventListener('pointerdown', hideTip, true);
  document.addEventListener('scroll', hideTip, true);
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') hideTip(); }, true);
  window.addEventListener('blur', hideTip);
}

/**
 * Provider の文では、mapper のメソッドのあとに Provider のメソッドのソースを続けて表示する。
 * 区切りの行（// ---- Provider: パス:行 ----）から先は、Provider のファイルの行番号にする。
 */
function renumberProviderLines(code) {
  let next = null;
  for (const line of code.querySelectorAll('.line')) {
    const m = /^\/\/ ---- Provider: .*:(\d+) ----$/.exec(line.querySelector('.lc').textContent);
    if (m) {
      next = Number(m[1]);
      line.querySelector('.ln').textContent = '';
      line.classList.add('sep');
    } else if (next !== null) {
      line.querySelector('.ln').textContent = String(next++);
    }
  }
}

function gotoMark(pos) {
  if (!ui.marks.length) return;
  pos = (pos + ui.marks.length) % ui.marks.length;
  const code = $('code');
  code.querySelectorAll('mark.current').forEach((m) => m.classList.remove('current'));
  const range = ui.marks[pos].dataset.range;
  code.querySelectorAll(`mark[data-range="${range}"]`).forEach((m) => m.classList.add('current'));
  // scrollIntoView はページ全体も動かすことがあるので、コードの枠の中だけを動かす
  const box = code.getBoundingClientRect();
  const r = ui.marks[pos].getBoundingClientRect();
  code.scrollTop += r.top - box.top - box.height / 2 + r.height / 2;
  // 横は、一致が行の頭から見える範囲にあれば行の頭を見せ、無ければ一致の少し手前まで動かす。
  // 行番号の欄は横に動かないので、その幅を除いて考える
  const ln = code.querySelector('.ln');
  const gutter = ln ? ln.offsetWidth : 0;
  const left = r.left - box.left + code.scrollLeft;
  if (left + r.width <= code.clientWidth - 24) code.scrollLeft = 0;
  else code.scrollLeft = Math.max(0, left - gutter - 80);
  ui.markPos = pos;
  updateMatchPos();
}

function updateMatchPos() {
  $('match-pos').textContent = ui.marks.length
    ? `一致 ${ui.markPos >= 0 ? ui.markPos + 1 : '-'} / ${ui.marks.length}` : '';
}

/**
 * 字句（tokens）と一致の範囲（ranges）を重ねて、行ごとの要素を作る。
 * tokens は {s, e, c}（c は CSS のクラス）の配列で、文字列の全体を隙間なく覆う。
 * marks は conditionMarks の結果。条件の範囲を色の付いた要素で囲み、頭に札を入れる
 */
function buildCodeLines(text, tokens, ranges, firstLine, marks = []) {
  const frag = document.createDocumentFragment();
  let lineNo = firstLine;
  let lc = null;
  // いま開いている条件の範囲。node はいまの行に作った要素（行が変わると作り直す）
  let open = [];
  // start は行の頭の文字の位置。行の字下げの幅を --ind に入れ、折り返した続きをその幅に合わせる（app.css）
  const newLine = (start) => {
    lc = el('span', { class: 'lc' });
    for (const o of open) o.node = null;
    let width = 0;
    for (let i = start; i < text.length && (text[i] === ' ' || text[i] === '\t'); i++) width += text[i] === '\t' ? 8 : 1;
    if (width) lc.style.setProperty('--ind', `${width}ch`);
    frag.append(el('div', { class: 'line' }, el('span', { class: 'ln', text: String(lineNo++) }), lc));
  };
  const host = () => {
    let parent = lc;
    for (const o of open) {
      if (!o.node) {
        o.node = el('span', { class: 'cond-range r-' + o.kind });
        parent.append(o.node);
      }
      parent = o.node;
    }
    return parent;
  };
  const applyMark = (m) => {
    if (m.end) {
      // BRANCH は choose の中の分岐の終わり。choose そのものは開いたままにする
      const i = open.map((o) => o.kind).lastIndexOf(m.kind === 'BRANCH' ? 'CHOOSE' : m.kind);
      if (i >= 0) open = open.slice(0, m.kind === 'BRANCH' ? i + 1 : i);
      return;
    }
    if (m.kind !== 'BIND' && m.kind !== 'SELECTKEY') open.push({ kind: m.kind, node: null });
    host().append(conditionTag(m));
  };
  newLine(0);
  let ri = 0;
  let mi = 0;
  const started = new Set();
  const put = (parent, s, e, cls, rangeIdx) => {
    let node = cls ? el('span', { class: cls, text: text.slice(s, e) }) : document.createTextNode(text.slice(s, e));
    if (rangeIdx !== null) {
      const m = el('mark', { 'data-range': rangeIdx });
      if (!started.has(rangeIdx)) {
        started.add(rangeIdx);
        m.setAttribute('data-first', '');
      }
      m.append(node);
      node = m;
    }
    parent.append(node);
  };
  const emit = (s, e, cls, rangeIdx) => {
    // 行の区切りで分けて出す
    let pos = s;
    while (pos < e) {
      const nl = text.indexOf('\n', pos);
      const end = nl >= 0 && nl < e ? nl : e;
      // 行の頭の字下げには条件の範囲の色を付けない
      if (open.length && !lc.firstChild) {
        const indent = pos + /^\s*/.exec(text.slice(pos, end))[0].length;
        if (indent > pos) put(lc, pos, indent, '', rangeIdx);
        pos = indent;
      }
      if (end > pos) put(host(), pos, end, cls, rangeIdx);
      if (end < e) {
        newLine(end + 1);
        pos = end + 1;
      } else {
        pos = end;
      }
    }
  };
  for (const t of tokens) {
    let pos = t.s;
    while (pos < t.e) {
      while (mi < marks.length && marks[mi].pos <= pos) applyMark(marks[mi++]);
      while (ri < ranges.length && ranges[ri][1] <= pos) ri++;
      let end = mi < marks.length ? Math.min(t.e, marks[mi].pos) : t.e;
      let rangeIdx = null;
      if (ri < ranges.length) {
        const [rs, re] = ranges[ri];
        if (rs <= pos) {
          rangeIdx = ri;
          end = Math.min(end, re);
        } else {
          end = Math.min(end, rs);
        }
      }
      emit(pos, end, t.c, rangeIdx);
      pos = end;
    }
  }
  while (mi < marks.length) applyMark(marks[mi++]);
  return frag;
}

// ---------------------------------------------------------------- 色付け

const SQL_KEYWORDS = new Set((
  'SELECT FROM WHERE AND OR NOT IN IS NULL LIKE ESCAPE BETWEEN EXISTS JOIN INNER LEFT RIGHT FULL OUTER CROSS NATURAL ' +
  'ON USING AS GROUP BY ORDER HAVING LIMIT OFFSET FETCH FIRST NEXT ROW ROWS ONLY UNION ALL DISTINCT INSERT INTO ' +
  'VALUES UPDATE SET DELETE MERGE MATCHED THEN WHEN ELSE END CASE WITH RECURSIVE ASC DESC NULLS LAST CREATE TABLE ' +
  'ALTER DROP INDEX VIEW TRUNCATE RETURNING OVER PARTITION COUNT SUM AVG MIN MAX COALESCE NVL CAST INTERVAL TRUE ' +
  'FALSE FOR LOCK SHARE NOWAIT SKIP LOCKED DUAL ROWNUM CONNECT PRIOR START MINUS INTERSECT EXCEPT LATERAL ANY SOME ' +
  'DEFAULT CONFLICT DO NOTHING DUPLICATE KEY IGNORE REPLACE TOP').split(' '));

// 4 番目の組はプレースホルダ。MyBatis の #{...}、JDBC と MyBatis-Plus の ?、JPA の ?1 と :name。
// PostgreSQL の型の変換（::int）の「:」と、JSON の演算子（?|、?&）の「?」は、プレースホルダにしない。
// MySQL の # のコメント、PostgreSQL の $$ や $tag$ で囲んだ文字列、"名前" と `名前` は、中の ? や :name を
// プレースホルダにしない。PostgreSQL の JSON の演算子（#>、#>>、#-）の # は、コメントの始まりにしない
const SQL_RE = /(\/\*[\s\S]*?(?:\*\/|$))|(--[^\n]*|(?<![\p{L}\p{N}_$&])#(?![{>-])[^\n]*)|('(?:[^']|'')*'?|\$(?<tag>[\p{L}_][\p{L}\p{N}_]*)?\$[\s\S]*?(?:\$\k<tag>\$|$))|(#\{[^}]*\}?|\?(?![|&])\d*|(?<!:):[\p{L}_][\p{L}\p{N}_]*)|(\$\{[^}]*\}?)|(&[#\w]+;)|(\d+(?:\.\d+)?)(?![\p{L}\p{N}_])|([\p{L}_][\p{L}\p{N}_$]*|"(?:[^"]|"")*"?|`[^`]*`?)|(\s+)|([\s\S])/uy;
// サーバーの SqlResolver が、動的 SQL の条件などの印として展開した SQL に入れるコメント
const CONDITION_RE = /\/\*(?:(END) (IF|INCLUDE|CHOOSE|FOREACH)|(CHOOSE|OTHERWISE)|(IF|WHEN|INCLUDE|FOREACH|BIND|SELECTKEY)(?: ([\s\S]*?))?)\*\//y;

/**
 * 印の付いた SQL（annotated）と印の無い SQL（plain）を前から突き合わせて、plain のどこに条件の札を入れるかを決める。
 * plain にもあるコメントは mapper に書いてあるものなので、印と同じ形でも札にしない。
 * 空白のほかに違いがあって突き合わせられなければ null
 */
function conditionMarks(annotated, plain) {
  const space = /\s/;
  const skip = (s, i) => { while (i < s.length && space.test(s[i])) i++; return i; };
  const writtenAt = (mark, at) => {
    let p = at;
    for (let i = skip(mark, 0); i < mark.length; i = skip(mark, i + 1)) {
      p = skip(plain, p);
      if (plain[p] !== mark[i]) return false;
      p++;
    }
    return true;
  };
  const marks = [];
  let a = skip(annotated, 0);
  let p = 0;
  let last = 0;
  while (a < annotated.length) {
    CONDITION_RE.lastIndex = a;
    const m = CONDITION_RE.exec(annotated);
    if (m && !writtenAt(m[0], p)) {
      const kind = m[2] || m[3] || m[4];
      // 分岐には終わりの印が無いので、次の分岐の始まりか choose の終わりを、前の分岐の終わりとする
      if (kind === 'WHEN' || kind === 'OTHERWISE' || (m[1] && kind === 'CHOOSE')) {
        last = Math.max(last, p);
        marks.push({ pos: last, end: true, kind: 'BRANCH' });
      }
      // 始まりは次の語の前に、終わりは前の語のすぐ後ろに置く
      last = Math.max(last, m[1] ? p : skip(plain, p));
      marks.push({ pos: last, end: !!m[1], kind, text: m[5] || '' });
      a = skip(annotated, a + m[0].length);
      continue;
    }
    p = skip(plain, p);
    if (plain[p] !== annotated[a]) return null;
    p++;
    a = skip(annotated, a + 1);
  }
  return skip(plain, p) === plain.length ? marks : null;
}

/** 条件の札の文言と説明。expr は式や名前で、等幅の字で出す */
function conditionLabel(kind, text) {
  switch (kind) {
    case 'IF':
      return { expr: text, after: 'のとき', tip: 'この条件に当てはまるときだけ、色の付いた範囲が SQL に入ります（<if>）。' };
    case 'WHEN':
      return { expr: text, after: 'のとき', tip: '前の候補に当てはまらず、この条件に当てはまるときだけ、色の付いた範囲が SQL に入ります（<when>）。' };
    case 'OTHERWISE':
      return { before: 'どれでもないとき', tip: 'ほかの候補のどれにも当てはまらないときだけ、色の付いた範囲が SQL に入ります（<otherwise>）。' };
    case 'CHOOSE':
      return { before: 'どれか 1 つ', tip: 'この中の候補のうち、最初に当てはまった 1 つだけが SQL に入ります（<choose>）。' };
    case 'FOREACH': {
      const c = /collection="([^"]*)"/.exec(text);
      return { expr: c ? c[1] : '', after: 'の数だけ繰り返す', tip: `色の付いた範囲を、値の数だけ繰り返します（<foreach>）。\n${text}` };
    }
    case 'INCLUDE':
      return { before: '共通の SQL', expr: text.split(' ')[0].split('.').pop(), tip: `<sql> に書いた SQL を、ここに入れています（<include>）。\n${text}` };
    case 'BIND':
      return { before: '変数', expr: text, tip: 'SQL の中で使う変数を作ります（<bind>）。' };
    default: {
      const sql = text.indexOf(': ');
      return {
        before: /(^| )order=BEFORE/i.test(text) ? 'この文の前に実行' : 'この文の後に実行', expr: sql < 0 ? '' : text.slice(sql + 2),
        tip: `キーの値を取る SQL です（<selectKey>、@SelectKey）。\n${sql < 0 ? text : text.slice(0, sql)}`,
      };
    }
  }
}

function conditionTag(mark) {
  const l = conditionLabel(mark.kind, mark.text);
  return el('span', { class: 'cond-tag', 'data-tip': l.tip + '\n札はコピーに入りません。' },
    l.before ? el('span', { text: l.before }) : null, l.expr ? el('code', { text: l.expr }) : null,
    l.after ? el('span', { text: l.after }) : null);
}

/** SQL を字句に分ける。text の start から end までを対象にする */
function tokenizeSql(text, start, end) {
  const tokens = [];
  const push = (s, e, c) => {
    const last = tokens[tokens.length - 1];
    if (last && last.c === c && last.e === s && c === '') last.e = e;
    else tokens.push({ s, e, c });
  };
  SQL_RE.lastIndex = start;
  while (SQL_RE.lastIndex < end) {
    const s = SQL_RE.lastIndex;
    const m = SQL_RE.exec(text);
    if (!m) break;
    let e = SQL_RE.lastIndex;
    if (e > end) {
      e = end;
      SQL_RE.lastIndex = end;
    }
    let c = '';
    if (m[1]) c = m[1].startsWith('/*include ') ? 'aw' : 'c';
    else if (m[2]) c = 'c';
    else if (m[3]) c = 's';
    // m[4] は $tag$ の名前
    else if (m[5]) c = 'p';
    else if (m[6]) c = 'v';
    else if (m[7]) c = 'xd';
    else if (m[8]) c = 'n';
    else if (m[9]) c = SQL_KEYWORDS.has(m[9].toUpperCase()) ? 'k' : '';
    push(s, e, c);
  }
  return tokens;
}

/** mapper XML を字句に分ける。タグの外の文字は SQL として色を付ける */
function tokenizeXml(text) {
  const tokens = [];
  let pos = 0;
  const n = text.length;
  const sql = (s, e) => { if (e > s) tokens.push(...tokenizeSql(text, s, e)); };
  while (pos < n) {
    const lt = text.indexOf('<', pos);
    if (lt < 0) { sql(pos, n); break; }
    sql(pos, lt);
    if (text.startsWith('<!--', lt)) {
      const e = text.indexOf('-->', lt);
      const end = e < 0 ? n : e + 3;
      tokens.push({ s: lt, e: end, c: 'xc' });
      pos = end;
    } else if (text.startsWith('<![CDATA[', lt)) {
      tokens.push({ s: lt, e: lt + 9, c: 'xd' });
      const e = text.indexOf(']]>', lt + 9);
      const end = e < 0 ? n : e;
      sql(lt + 9, end);
      if (e >= 0) tokens.push({ s: e, e: e + 3, c: 'xd' });
      pos = e < 0 ? n : e + 3;
    } else {
      pos = tokenizeTag(text, lt, tokens);
    }
  }
  return tokens;
}

const JAVA_KEYWORDS = new Set((
  'abstract assert boolean break byte case catch char class const continue default do double else enum extends ' +
  'final finally float for goto if implements import instanceof int interface long native new package private ' +
  'protected public return short static strictfp super switch synchronized this throw throws transient try void ' +
  'volatile while var record yield sealed permits non-sealed').split(' '));
const JAVA_LITERALS = new Set(['true', 'false', 'null']);
// 型の名前のように、メソッドを宣言するときに名前の前に来る語
const JAVA_PRIMITIVES = new Set('boolean byte char double float int long short void var'.split(' '));

const JAVA_RE = /(\/\*[\s\S]*?(?:\*\/|$))|(\/\/[^\n]*)|("""[\s\S]*?(?:"""|$))|("(?:[^"\\\n]|\\.)*"?)|('(?:[^'\\\n]|\\.)*'?)|(@[\p{L}_][\p{L}\p{N}_.]*)|(0[xX][\da-fA-F_]+[lL]?|0[bB][01_]+[lL]?|\d[\d_]*(?:\.[\d_]*)?(?:[eE][+-]?\d+)?[lLfFdD]?)(?![\p{L}\p{N}_])|([\p{L}_$][\p{L}\p{N}_$]*)|(\s+)|([\s\S])/uy;
const JAVA_CALL_RE = /\s*\(/y;
// SQL を書いた文字列か。大文字で書いた SQL の語があるものだけにして、ふつうの文の select などに色を付けない
const JAVA_SQL_STRING_RE = /\b(?:SELECT|INSERT|UPDATE|DELETE|FROM|WHERE|JOIN|VALUES|SET|ORDER BY|GROUP BY|AND|OR)\b|<script>|#\{/;

/**
 * Java のソースを字句に分ける。キーワード、型、メソッドの宣言と呼び出し、定数、アノテーション、
 * Javadoc のタグ、文字列のエスケープに色を付ける。SQL を書いた文字列は、SQL の語と #{...}・${...} にも色を付ける。
 * 丸かっこと波かっこは、ソースのタブで範囲を調べるので、色の無い字句（c が空）のままにする
 */
function tokenizeJava(text) {
  const tokens = [];
  const push = (s, e, c) => {
    const last = tokens[tokens.length - 1];
    if (last && last.c === c && last.e === s && c === '') last.e = e;
    else tokens.push({ s, e, c });
  };
  // 直前の空白とコメントでない字句（メソッドの宣言か呼び出しかを決めるのに使う）
  let prev = null;
  JAVA_RE.lastIndex = 0;
  while (JAVA_RE.lastIndex < text.length) {
    const s = JAVA_RE.lastIndex;
    const m = JAVA_RE.exec(text);
    if (!m) break;
    const e = JAVA_RE.lastIndex;
    if (m[1]) {
      if (m[1].startsWith('/**')) javadocTokens(text, s, e, push);
      else push(s, e, 'c');
      continue;
    }
    if (m[2]) { push(s, e, 'c'); continue; }
    if (m[9]) { push(s, e, ''); continue; }
    let c = '';
    if (m[3] || m[4]) {
      javaStringTokens(text, s, e, push);
      prev = { c: 's', text: '' };
      continue;
    }
    if (m[5]) {
      escapeTokens(text, s, e, push);
      prev = { c: 's', text: '' };
      continue;
    }
    if (m[6]) c = 'an';
    else if (m[7]) c = 'n';
    else if (m[8]) c = javaWordClass(m[8], text, e, prev);
    push(s, e, c);
    prev = { c, text: m[0], before: text[s - 1] || '' };
  }
  return tokens;
}

/** 名前の色。続きに「(」があればメソッド、前に型の名前があれば宣言とする */
function javaWordClass(word, text, end, prev) {
  if (JAVA_LITERALS.has(word)) return 'jl';
  if (JAVA_KEYWORDS.has(word)) return 'k';
  if (/^[A-Z][A-Z0-9_]+$/.test(word)) return 'cn';
  JAVA_CALL_RE.lastIndex = end;
  const call = JAVA_CALL_RE.test(text);
  if (/^[A-Z]/.test(word)) return 'jt';
  if (!call) return '';
  // String findById( や List<User> findAll( のように、前が型の名前ならメソッドの宣言
  const declared = prev && (prev.c === 'jt' || (prev.c === '' && /^[\p{L}_$][\p{L}\p{N}_$]*$/u.test(prev.text))
    || (prev.c === 'k' && JAVA_PRIMITIVES.has(prev.text)) || prev.text === ']'
    // List<User> の >。比べる > と、ラムダの -> は除く（前に空白か - がある）
    || (prev.text === '>' && /[\p{L}\p{N}_$>?\]]/u.test(prev.before)));
  return declared ? 'jd' : 'jf';
}

/** Javadoc のコメント。@param や {@link ...} のタグに色を付ける */
function javadocTokens(text, s, e, push) {
  const re = /\{@[a-zA-Z]+[^}]*\}|(^|[\s*])@[a-zA-Z]+/gm;
  const body = text.slice(s, e);
  let pos = 0;
  for (const m of body.matchAll(re)) {
    const lead = m[1] ? m[1].length : 0;
    const ts = m.index + lead;
    if (ts > pos) push(s + pos, s + ts, 'c');
    push(s + ts, s + m.index + m[0].length, 'jc');
    pos = m.index + m[0].length;
  }
  if (pos < body.length) push(s + pos, e, 'c');
}

/** 文字列。SQL を書いた文字列なら SQL の語に色を付け、そうでなければエスケープに色を付ける */
function javaStringTokens(text, s, e, push) {
  if (!JAVA_SQL_STRING_RE.test(text.slice(s, e))) {
    escapeTokens(text, s, e, push);
    return;
  }
  for (const t of tokenizeSql(text, s, e)) {
    // SQL の語、プレースホルダ（#{...}、?、:name）、${...} のほかは、文字列の色にする（コメントや SQL の文字列も含む）
    const c = t.c === 'k' ? 'jk' : t.c === 'p' || t.c === 'v' ? t.c : 's';
    if (c === 's') escapeTokens(text, t.s, t.e, push);
    else push(t.s, t.e, c);
  }
}

/** 文字列の中の \n や \" のようなエスケープに色を付ける */
function escapeTokens(text, s, e, push) {
  // 文字列の範囲だけを探す。全体の text を探すと、エスケープの無い文字列ごとにファイルの終わりまで探して遅くなる
  const body = text.slice(s, e);
  let pos = 0;
  for (const m of body.matchAll(/\\(?:u+[0-9a-fA-F]{4}|[0-7]{1,3}|[\s\S]|$)/g)) {
    if (m.index > pos) push(s + pos, s + m.index, 's');
    push(s + m.index, s + m.index + m[0].length, 'je');
    pos = m.index + m[0].length;
  }
  if (pos < body.length) push(s + pos, e, 's');
}

function tokenizeTag(text, lt, tokens) {
  const n = text.length;
  let pos = lt + 1;
  if (text[pos] === '/' || text[pos] === '?' || text[pos] === '!') pos++;
  while (pos < n && /[\w:.-]/.test(text[pos])) pos++;
  tokens.push({ s: lt, e: pos, c: 'xt' });
  while (pos < n) {
    const ch = text[pos];
    if (ch === '>') { tokens.push({ s: pos, e: pos + 1, c: 'xt' }); return pos + 1; }
    if ((ch === '/' || ch === '?') && text[pos + 1] === '>') { tokens.push({ s: pos, e: pos + 2, c: 'xt' }); return pos + 2; }
    if (ch === '"' || ch === "'") {
      const close = text.indexOf(ch, pos + 1);
      const end = close < 0 ? n : close + 1;
      tokens.push({ s: pos, e: end, c: 'xv' });
      pos = end;
    } else if (/[\w:.-]/.test(ch)) {
      const s = pos;
      while (pos < n && /[\w:.-]/.test(text[pos])) pos++;
      tokens.push({ s, e: pos, c: 'xa' });
    } else {
      tokens.push({ s: pos, e: pos + 1, c: '' });
      pos++;
    }
  }
  return pos;
}

// ---------------------------------------------------------------- 操作

const CALLERS_FROM_GRAPH = '呼び出し元の検索では見つからず、影響範囲と同じ呼び出しの木で見つけた呼び出しです'
  + '（2 つは型の決め方が少し違います）。';
const CALLERS_PENDING = '呼び出しの木を作っています。作り終えたら、呼び出しの木で見つけた呼び出し元を足します。';

/** 呼び出し元が見つからないときに添える但し書き。見つからないことを、使われていないことと取り違えないように */
const CALLERS_NONE_NOTE = '見つからなくても、使われていないとは限りません。リフレクション、メソッドの戻り値から組み立てた'
  + '文の id、Kotlin のソースからの呼び出しは探していません。';

/**
 * 結果に入っていないかもしれないものの知らせ。gaps はサーバーが検索ごとに返すもので、ライブラリが作る文（libraries）と、
 * SQL の見つからない mapper の呼び出しの数（unresolvedCalls）と、ストアドプロシージャか関数を呼ぶ文の数（routines と、
 * そのうちテーブルと列の条件で外れた routinesOutside）と、テーブルか列を読み切れない文の数（unread と、除く条件に
 * 当てはまるのに残っているかもしれない unreadExcluded）。テーブルを推定できるものは検索のテーブルの条件と
 * 一致するときだけ入っている
 */
function gapText(view, gaps) {
  const s = ui.appState || {};
  const g = shownGaps(gaps);
  const parts = [];
  // SQL の一覧（list）では、文そのものが一覧に入っていない
  const what = view === 'impact' ? 'の経路' : view === 'columns' ? 'の列' : view === 'list' ? '' : 'のテーブル';
  if (s.unreadableFiles) {
    parts.push(`読めなかったファイルが ${s.unreadableFiles} 個あります（解析できない mapper XML や Java のソースなど）。`);
  }
  if (g.libraries && g.libraries.length) {
    parts.push(`${g.libraries.join('、')} が作る文（SQL がソースに無い文）${what}は、ここに入っていません。`);
  }
  if (g.unresolvedCalls) {
    parts.push(`SQL の見つからない mapper の呼び出しが ${g.unresolvedCalls} か所あります（ライブラリが作る文など）。`
      + (view === 'list' ? '' : `その呼び出し${what}はここに入っていません。`));
  }
  // CRUD 表と列の使われ方の表には、一致した文の中のプロシージャで使うテーブルが入っていない。
  // SQL の一覧と影響範囲には、テーブルと列の条件で外れた文そのものが入っていない
  if ((view === 'tables' || view === 'columns') && g.routines) {
    parts.push(`ストアドプロシージャか関数を呼ぶ文が ${g.routines} 件あります。`
      + `その中で使う${view === 'columns' ? '列' : 'テーブル'}はここに入っていません。`);
  } else if ((view === 'list' || view === 'impact') && g.routinesOutside) {
    parts.push(`ストアドプロシージャか関数を呼ぶ文 ${g.routinesOutside} 件は、その中で使うテーブルが分からないので、`
      + `テーブルと列の条件に一致しません。${view === 'impact' ? 'その文の経路はここに入っていません。' : ''}`);
  }
  if (g.unread) {
    const names = g.unreadStatements.slice(0, 3).map((x) => x.fullId.split('.').slice(-2).join('.')).join('、');
    parts.push(`テーブルか列を読み切れないために、条件に一致しなかったのかもしれない文が ${g.unread} 件あります（${names}`
      + `${g.unread > 3 ? ' など' : ''}）。${view === 'list' ? '' : `その文${what}はここに入っていません。`}`);
  }
  if (g.unreadExcluded) {
    parts.push(`一致した文のうち ${g.unreadExcluded} 件は、テーブルか列を読み切れないので、除く条件（-）に当てはまるのに残っているかもしれません。`);
  }
  if (view === 'columns' && g.unreadInside) {
    parts.push(`一致した文のうち ${g.unreadInside} 件は、読み切れない列があります。その列はここに入っていません。`);
  }
  if (view === 'columns' && s.exampleClasses) {
    parts.push('MyBatis Generator の Example で組み立てる条件の列は、数えていません。');
  }
  if (s.kotlinFiles) parts.push(`Kotlin のソース ${s.kotlinFiles} 個は読んでいません。`);
  return parts.join('');
}

/** CRUD 表（tables）、列の使われ方（columns）、影響範囲（impact）の上に出す知らせ。無ければ空の配列 */
function gapNotes(view, gaps) {
  const text = gapText(view, gaps);
  return text ? [el('br'), text, warningsLink()] : [];
}

/** 「条件に合うかもしれない文」の知らせを出すか。既定は出す */
function unreadShown() {
  return localStorage.getItem('hideUnread') !== '1';
}

/** 設定で「条件に合うかもしれない文」の知らせを出さないことにしていれば、その数を 0 にした gaps */
function shownGaps(gaps) {
  const g = gaps || {};
  return unreadShown() ? g : { ...g, unread: 0, unreadExcluded: 0, unreadStatements: [] };
}

/**
 * 「条件に合うかもしれない文」の知らせを出すかどうかを変え、開いている一覧か表の注記を作り直す。
 * 検索はやり直さない。やり直すと、知らせから開いた文（一覧に無い文）の詳細が閉じる
 */
function setUnreadShown(show) {
  if (show === unreadShown()) return;
  localStorage.setItem('hideUnread', show ? '0' : '1');
  // 条件が正しくないときは、結果も注記も隠してある
  if (!ui.generation || !$('search-error').hidden) return;
  renderResultsGap();
  if (ui.listView === 'tables') loadTables();
  if (ui.listView === 'columns') loadColumns();
  if (ui.listView === 'impact') loadImpact();
}

/** 条件に一致しなかったのかもしれない文の名前。押すと、一覧に無くても詳細を表示する */
function unreadList(gaps) {
  const list = (gaps && gaps.unreadStatements) || [];
  if (!list.length) return null;
  return el('ul', { class: 'unread-list' }, ...list.map((x) => el('li', {},
    el('button', { type: 'button', class: 'linkish mono', text: x.fullId, onclick: () => select(x.idx) }))),
  gaps.unread > list.length ? el('li', { class: 'muted', text: `ほか ${gaps.unread - list.length} 件` }) : null,
  el('li', { class: 'unread-off' }, el('button', {
    type: 'button', class: 'linkish', text: 'この知らせを出さない',
    'data-tip': 'テーブルか列を読み切れない文が条件から外れても、知らせなくなります。「設定」で、また出すようにできます。',
    onclick: () => {
      setUnreadShown(false);
      toast('条件に合うかもしれない文を知らせないようにしました。「設定」で、また出すようにできます。');
    },
  })));
}

function warningsLink() {
  return el('button', { type: 'button', class: 'linkish', text: '警告を見る', onclick: () => showWarnings() });
}

/**
 * SQL の一覧の上の注記。一覧に入っていない文（ライブラリが作る文など）があることと、called:no で絞り込んだときに、
 * 呼び出し元が見つからなくても使われていないとは限らないこと
 */
function renderResultsGap() {
  const box = $('results-gap');
  const parts = [];
  const gap = gapText('list', ui.searchGaps);
  const seen = shownGaps(ui.searchGaps);
  if (gap) {
    // 一覧の幅が狭くても注記で一覧の文が隠れないように、1 行の見出しにして、理由は開いて読む
    parts.push(el('details', {},
      // 検索ごとに変わる件数は、開かなくても見えるように見出しに出す
      el('summary', {}, seen.unread
        ? el('strong', { text: `条件に合うかもしれないのに、この一覧に入っていない文が ${ui.searchGaps.unread} 件あります。` })
        : seen.unreadExcluded
          ? el('strong', { text: `除く条件に合うかもしれないのに、この一覧に残っている文が ${seen.unreadExcluded} 件あります。` })
          : 'この一覧に入っていない文があります。', warningsLink()),
      el('div', { text: gap }), unreadList(seen)));
  }
  // 検索した条件で決める（検索窓を書き換えただけのときは変えない）。-called:yes も同じ絞り込み
  const calledNo = (ui.searchQ || '').trim().split(/\s+/)
    .some((t) => ['called:no', '-called:yes'].includes(t.toLowerCase()));
  if (calledNo) parts.push(el('div', { text: `呼び出し元が見つからない文の一覧です。${CALLERS_NONE_NOTE}` }));
  // 条件の句や値の打ち間違い。案内が無いと、0 件になった理由が分からない
  for (const p of ui.searchProblems || []) parts.push(el('div', { class: 'problem', text: p }));
  box.replaceChildren(...parts);
  box.hidden = !parts.length;
}

/** 「クラス.メソッド」の名前。メソッドを目立たせ、長いときは「.」のあとで折り返す */
function methodName(name) {
  const dot = name.lastIndexOf('.');
  return el('span', { class: 'method mono' },
    dot > 0 ? el('span', { class: 'cls', text: name.slice(0, dot + 1) }) : null, dot > 0 ? el('wbr') : null,
    el('b', { text: name.slice(dot + 1) }));
}

/** 図の左側。文を呼び出している Java のコード。押すと「ソース」のタブに、呼び出している行を表示する */
function renderCallers(d) {
  const pending = d.callersPending
    ? el('span', { class: 'spinner small', tabindex: '0', role: 'img', 'aria-label': CALLERS_PENDING, 'data-tip': CALLERS_PENDING }) : null;
  const items = d.callers.map((c, i) => {
    // 呼び出しの木で見つけた呼び出しは、メソッドの番号と行で場所を示す
    const fromGraph = c.methodId !== undefined;
    const target = fromGraph ? { method: c.methodId, line: c.line } : { idx: ui.selectedIdx, caller: i };
    const go = () => showSource(target);
    return el('li', { class: 'rel-node' }, el('div', {
      class: 'rel-card caller', role: 'button', tabindex: '0',
      title: `${c.relativePath}:${c.line}\n${c.code}` + (fromGraph ? `\n${CALLERS_FROM_GRAPH}` : ''),
      act: { kind: 'caller', target, path: normPath(c.relativePath), line: c.line, method: c.method, click: 'show' },
      onclick: go,
      onkeydown: (e) => { if (e.key === 'Enter') { e.preventDefault(); go(); } },
    },
    el('div', { class: 'caller-head' },
      methodName(c.method),
      impactNoteBadge(c.note),
      c.via ? impactViaBadge(c.via) : null),
    el('div', { class: 'caller-sub' },
      el('code', { class: 'call', text: c.code }),
      el('span', { class: 'where mono' },
        el('span', { class: 'where-file', text: c.relativePath.split(/[\\/]/).pop() }), `:${c.line}`))));
  });
  // 見つからないことを、使われていないことと取り違えないように、短い但し書きを添える（詳しくはマウスを乗せると出す）
  const none = d.callersPending ? ['調べています…']
    : ['見つかりません', el('span', { class: 'ghost-sub' }, '未使用とは限りません', icon('info'))];
  return el('section', { class: 'rel-callers' },
    el('h4', { class: 'rel-h' }, icon('code'), '呼び出し元', el('span', { class: 'rel-count', text: d.callers.length }), pending,
      d.callers.length ? el('button', {
        type: 'button', class: 'rel-trace', 'aria-label': '呼び出し元をさかのぼる', 'data-tip': '呼び出し元のコードを、入口までさかのぼって読む', onclick: () => switchPane('flow'),
      }, icon('flow'), el('span', { class: 'trace-label', text: 'さかのぼる' })) : null),
    items.length
      ? el('ul', { class: 'rel-list' }, ...withMore(items, MAX_REL_CALLERS, (b) => el('li', { class: 'rel-node' }, b), 'callers'))
      : el('div', { class: 'rel-list' }, el('div', { class: 'rel-node' }, el('div', {
        class: 'rel-card ghost', tabindex: '0', 'data-tip': d.callersPending ? CALLERS_PENDING : CALLERS_NONE_NOTE,
      }, ...none))));
}

/** MyBatis-Plus の文の呼び出し元ごとに、Wrapper の条件を付けた SQL を並べる。行を押すとソースのタブでその行を表示する */
function renderWrappers(d) {
  const wrappers = d.wrappers || [];
  // 呼び出しの木で見つけた呼び出し元（methodId のあるもの）は、読み込みのあとで見つけるので、Wrapper を読んでいない
  const unread = d.takesWrapper ? d.callers.filter((c) => c.methodId !== undefined).length : 0;
  if (!wrappers.length && !unread) return null;
  return el('details', { class: 'cols vars', id: 'd-wrappers', open: '' },
    el('summary', {
      text: `Wrapper の条件（${wrappers.length}）`,
      'data-tip': '呼び出し元で組み立てている Wrapper の条件、並べ替え、更新の列を付けた SQL です。'
        + 'if や真偽値の引数で付いたり付かなかったりする条件は、すべて付けています。'
        + '「…」は、エンティティのすべての列です。',
    }),
    el('div', { class: 'var-list' }, el('ul', { class: 'var-sites' }, ...wrappers.map((w) => {
      const go = () => showSource({ path: w.path, line: w.line });
      return el('li', {
        class: 'var-site', role: 'button', tabindex: '0',
        title: `${w.path}:${w.line}\nクリックすると、このファイルのこの行を表示します`,
        act: { kind: 'caller', target: { path: w.path, line: w.line }, path: w.path, line: w.line, method: w.method, click: 'show' },
        onclick: go,
        onkeydown: (e) => { if (e.key === 'Enter') { e.preventDefault(); go(); } },
      }, el('div', { class: 'var-r1' },
        el('span', { class: 'where mono', text: `${w.path.split('/').pop()}:${w.line}` }),
        el('span', { class: 'method', text: w.method }),
        w.unread ? el('span', {
          class: 'var-kind', text: '読み切れない条件あり',
          'data-tip': 'ほかのメソッドから受け取った Wrapper や、値の決まらない列の名前など、読めない条件があります。その列は入っていません。',
        }) : null),
      ...w.sqls.map((sql) => el('code', { class: 'wrapper-sql', text: sql })));
    })), unread ? el('div', {
      class: 'var-note',
      text: `呼び出しの木で見つけた呼び出し元 ${unread} か所の Wrapper は読んでいません。その条件の列は、ここと検索と表に入っていません。`,
    }) : null));
}

async function openFile() {
  if (ui.selectedIdx === null) return;
  try {
    await api('open', { idx: ui.selectedIdx, gen: ui.generation }, 'POST');
    toast('ファイルを開きました');
  } catch (e) {
    toast(e.message, true);
  }
}

async function revealFile() {
  if (ui.selectedIdx === null) return;
  try {
    await api('reveal', { idx: ui.selectedIdx, gen: ui.generation }, 'POST');
  } catch (e) {
    toast(e.message, true);
  }
}

const EXPORT_TITLE = {
  statements: '検索に一致した文をファイルに出力します。形式は CSV、JSON、Markdown、HTML から選べます',
  tables: '表示しているテーブル（CRUD）の表を、絞り込みと並び順のままファイルに出力します。形式は CSV、JSON、Markdown、HTML から選べます',
  columns: '表示している列の使われ方の表を、絞り込みと並び順のままファイルに出力します。形式は CSV、JSON、Markdown、HTML から選べます',
  impact: '検索に一致した文の影響範囲をファイルに出力します。形式は CSV、JSON、Markdown、HTML から選べます',
};

/** 出力する形式。name は API に渡す名前、ext は拡張子、use はメニューに添える使いみち */
const EXPORT_FORMATS = [
  { name: 'html', ext: 'html', type: 'text/html', label: 'HTML', use: 'ブラウザーで読む、印刷する' },
  { name: 'csv', ext: 'csv', type: 'text/csv', label: 'CSV', use: 'Excel で開く' },
  { name: 'json', ext: 'json', type: 'application/json', label: 'JSON', use: 'スクリプトやほかのツールで使う' },
  { name: 'markdown', ext: 'md', type: 'text/markdown', label: 'Markdown', use: 'Issue や Wiki に貼る' },
];

/** 出力する形式を選ぶメニューを、ボタンの下に出す */
function openExportMenu(button) {
  const r = button.getBoundingClientRect();
  openMenu({
    title: '出力する形式',
    items: EXPORT_FORMATS.map((f) => ({ label: f.label, key: f.use, run: () => exportAs(f) })),
  }, r.left, r.bottom + 2);
}

/** 表示している一覧（文、テーブルの CRUD 表、列の使われ方の表）に合わせて、ファイルに出力する条件を作る */
function exportParams() {
  const p = { ...searchParams(), kind: ui.listView, gen: ui.generation };
  if (ui.listView === 'tables') {
    Object.assign(p, { filter: $('crud-filter').value.trim(), rowSort: ui.crudSort.key, desc: ui.crudSort.desc ? 1 : 0 });
  } else if (ui.listView === 'columns') {
    Object.assign(p, {
      table: $('colview-table').value.trim(), filter: $('colview-filter').value.trim(),
      rowSort: ui.colSort.key, desc: ui.colSort.desc ? 1 : 0,
    });
  }
  return p;
}

async function exportAs(format) {
  if (!ui.generation) {
    toast('フォルダを読み込んでから出力してください。', true);
    return;
  }
  try {
    const text = await api('export', { ...exportParams(), format: format.name });
    // fetch の text() は先頭の BOM を取り除く。BOM が無いと、Excel が日本語を文字化けさせる
    const blob = new Blob([format.name === 'csv' ? `\uFEFF${text}` : text], { type: `${format.type};charset=utf-8` });
    const suffix = { statements: '', tables: '-crud', columns: '-columns', impact: '-impact' }[ui.listView] || '';
    const a = el('a', { href: URL.createObjectURL(blob), download: `java-sql-search${suffix}-${timestamp()}.${format.ext}` });
    document.body.append(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 10000);
  } catch (e) {
    toast(e.message, true);
    // ほかのタブで読み込み直したときは、いまのフォルダの結果に表示し直す
    if (e.status === 409 && ui.generation) runSearch();
  }
}

/** 表の見出しを、クリックとキーボードの Enter で並べ替えられるようにする */
function sortableHeader(th, sort) {
  if (!th.dataset.sort) return;
  th.tabIndex = 0;
  th.addEventListener('click', sort);
  th.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); sort(); } });
}

function timestamp() {
  const d = new Date();
  const p = (x) => String(x).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}`;
}

/** 警告とお知らせの画面に、項目として並べる数の上限（種類ごと） */
const MAX_WARNING_ITEMS = 500;

/**
 * 読み込みの警告とお知らせの画面を開く。警告（確かめることのあるもの）とお知らせ（対応の要らない説明）を分けて並べる。
 * focus が 'notes' なら、お知らせの見出しまで動かして開く
 */
async function showWarnings(focus) {
  let r;
  try {
    r = await api('warnings');
  } catch (e) {
    toast(e.message, true);
    return;
  }
  // ほかのタブで読み込み直したあとなら、警告と一緒に一覧もいまのフォルダの結果にする
  if (r.generation !== ui.generation) runSearch();
  const notes = r.notes || [];
  const dlg = $('warnings-dialog');
  const section = (title, list, f, cls) => {
    const items = list.filter((w) => !f || w.toLowerCase().includes(f));
    if (!list.length) return [];
    // 警告が数千件あるプロジェクトでも画面が固まらないように、項目を作るのは上限まで。絞り込みとコピーはすべてが対象
    const shown = items.slice(0, MAX_WARNING_ITEMS);
    const more = items.length > shown.length
      ? [el('li', { class: 'more', text: `ほかに ${items.length - shown.length} 件あります。上の欄で絞り込むか、「コピー」ですべてを写してください。` })]
      : [];
    return [el('h3', { class: 'warnings-title ' + cls, text: `${title}（${items.length} 件${f ? ` / ${list.length} 件` : ''}）` }),
      el('ul', { class: 'warnings-list' }, ...shown.map(warningItem), ...more)];
  };
  const render = () => {
    const f = $('warnings-filter').value.trim().toLowerCase();
    $('warnings-list').replaceChildren(...section('確かめることのある警告', r.warnings, f, 'warn'),
      ...section('お知らせ（対応は要りません）', notes, f, 'notes'));
  };
  $('warnings-filter').value = '';
  $('warnings-filter').oninput = render;
  $('warnings-copy').onclick = () => copyText([
    ...(r.warnings.length ? ['警告', ...r.warnings] : []),
    ...(notes.length ? ['お知らせ', ...notes] : []),
  ].join('\n'), '警告とお知らせ');
  render();
  // 「警告」を続けて押すと、開いたダイアログをもう一度開こうとして例外になる
  if (!dlg.open) dlg.showModal();
  const target = focus === 'notes' ? dlg.querySelector('.warnings-title.notes') : null;
  $('warnings-list').scrollTop = target ? target.offsetTop - $('warnings-list').offsetTop : 0;
}

/**
 * 警告の 1 件を、1 文目を見出しにし、2 文目からを箇条書きにした項目にする。
 * 先頭のファイルの場所（mapper/UserMapper.xml:12: …）は見出しの前に等幅の字で出す
 */
function warningItem(w) {
  const m = /^([^\s:（。]+\.[A-Za-z]+(?::\d+)?): ([\s\S]*)$/.exec(w);
  const sentences = splitSentences(m ? m[2] : w);
  const head = el('div', { class: 'warning-head' },
    m ? el('span', { class: 'warning-loc', text: m[1] }) : null, sentences[0] || '');
  const rest = sentences.slice(1);
  return el('li', {}, head,
    rest.length ? el('ul', { class: 'warning-body' }, ...rest.map((s) => el('li', { text: s }))) : null);
}

/** 「。」で文に分ける。括弧（（）と「」）の中の「。」では分けない。分けた文の末尾には「。」を付ける */
function splitSentences(text) {
  const out = [];
  let depth = 0;
  let start = 0;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (c === '（' || c === '「') depth++;
    else if ((c === '）' || c === '」') && depth > 0) depth--;
    else if (c === '。' && depth === 0) {
      const s = text.slice(start, i + 1).trim();
      if (s !== '。') out.push(s);
      start = i + 1;
    }
  }
  const last = text.slice(start).trim();
  if (last) out.push(last.endsWith('。') ? last : last + '。');
  return out;
}

function showSettings() {
  $('editor-command').value = (ui.appState && ui.appState.editorCommand) || '';
  $('trace-variables').checked = !ui.appState || ui.appState.traceVariables !== false;
  $('show-unread').checked = unreadShown();
  $('settings-dialog').showModal();
  $('editor-command').focus();
}

async function saveSettings(ev) {
  ev.preventDefault();
  // 知らせを出すかはこの画面（ブラウザ）に保存するので、サーバーには送らない
  setUnreadShown($('show-unread').checked);
  try {
    const before = !ui.appState || ui.appState.traceVariables !== false;
    ui.appState = await api('settings', {
      editorCommand: $('editor-command').value, traceVariables: $('trace-variables').checked,
    }, 'POST');
    if (before !== ui.appState.traceVariables && ui.generation) {
      toast('設定を保存しました。${...} の値をたどるかどうかは、次に読み込んだときから変わります');
      $('settings-dialog').close();
      return;
    }
    $('settings-dialog').close();
    toast('設定を保存しました');
  } catch (e) {
    toast(e.message, true);
  }
}

async function quit() {
  if (!confirm('アプリを終了しますか？\n（このタブを閉じるだけなら、アプリはタスクトレイで動き続けます）')) return;
  try {
    await api('shutdown', {}, 'POST');
  } catch (e) {
    // 終了の途中で接続が切れることがある
  }
  document.body.replaceChildren(el('div', { class: 'ended', text: 'アプリを終了しました。このタブは閉じてかまいません。' }));
}

// ---------------------------------------------------------------- 検索条件の保存（URL の # 以降）

function currentMode() {
  const b = $('mode').querySelector('[aria-checked="true"]');
  return b ? b.dataset.mode : 'all';
}

function setMode(mode) {
  for (const b of $('mode').querySelectorAll('button')) {
    b.setAttribute('aria-checked', String(b.dataset.mode === mode));
  }
}

function typeChip(type) {
  return $('types').querySelector(`[data-type="${type}"]`);
}

function sourceChip(key) {
  return $('sources').querySelector(`[data-source="${key}"]`);
}

function chipOn(chip) {
  return chip.getAttribute('aria-pressed') === 'true';
}

function setChip(chip, on) {
  chip.setAttribute('aria-pressed', String(on));
}

/**
 * ボタンに件数を出す。桁が減っても、同じフォルダを開いているあいだはボタンの幅を保つ。
 * 幅が変わると、押すたびにボタンの並びが折り返したり戻ったりして、下の一覧が上下に動く
 */
function setChipCount(chip, n) {
  const count = chip.querySelector('.count');
  const text = String(n);
  const same = count.dataset.generation === String(ui.generation);
  const digits = Math.max(same ? Number(count.dataset.digits) : 0, text.length);
  count.dataset.generation = ui.generation;
  count.dataset.digits = digits;
  count.style.minWidth = digits + 'ch';
  count.textContent = text;
}

/** 種類か書き方のボタンを押したときの操作を付ける。Ctrl を押しながら押すと、同じ組の中でそのボタンだけを選ぶ */
function bindChips(box) {
  box.addEventListener('click', (e) => {
    const chip = e.target.closest('.chip');
    if (!chip) return;
    if (e.ctrlKey) {
      // 隠しているボタン（フォルダに無い書き方）は外さない。外すと、使わない書き方のボタンが並ぶ
      for (const c of box.querySelectorAll('.chip:not([hidden])')) setChip(c, c === chip);
    } else {
      setChip(chip, !chipOn(chip));
    }
    runSearch();
  });
}

function initSourceChips() {
  $('sources').replaceChildren(...SOURCES.map(([key, label]) => el('button', {
    type: 'button', class: 'chip src', 'data-source': key, 'aria-pressed': 'true', hidden: '',
  }, label + ' ', el('span', { class: 'count' }))));
}

/**
 * 書き方のボタンに件数を出す。counts に入っているのは、読み込んだフォルダにある書き方だけ。
 * フォルダに無い書き方のボタンと、書き方が 1 つしか無いときのボタンの並びは隠す。
 * 外しているボタンは、なぜ文が出ないのかが分かるように、フォルダに無くても出す
 */
function renderSourceChips(counts) {
  let shown = 0;
  let off = false;
  for (const [key] of SOURCES) {
    const chip = sourceChip(key);
    setChipCount(chip, key in counts ? counts[key] : 0);
    chip.hidden = !(key in counts) && chipOn(chip);
    if (!chip.hidden) shown++;
    if (!chipOn(chip)) off = true;
  }
  $('sources-group').hidden = shown < 2 && !off;
}

/** 種類と書き方のボタンのうち、外しているもの（「文の種類 INSERT・DELETE と、書き方 JPA」）。どれも外していなければ空 */
function excludedText() {
  const types = TYPES.filter((t) => !chipOn(typeChip(t)));
  const sources = SOURCES.filter(([k]) => !chipOn(sourceChip(k))).map(([, label]) => label);
  return [types.length ? `文の種類 ${types.join('・')}` : '', sources.length ? `書き方 ${sources.join('・')}` : '']
    .filter(Boolean).join(' と、');
}

/** 検索の条件を、URL の # 以降の形（q=users&mode=any など）にする。既定のままの指定は書かない */
function searchHash() {
  const p = searchParams();
  const h = new URLSearchParams();
  if (p.q) h.set('q', p.q);
  if (p.mode !== 'all') h.set('mode', p.mode);
  for (const k of ['case', 'word', 'ids']) if (p[k]) h.set(k, '1');
  if (p.types !== TYPES.join(',')) h.set('types', p.types);
  if (p.without) h.set('without', p.without);
  return h.toString();
}

function saveHash() {
  const hash = searchHash();
  history.replaceState(null, '', location.pathname + (hash ? '#' + hash : ''));
}

// ---------------------------------------------------------------- 検索の履歴

// 検索した条件を、URL の # 以降と同じ形で、このブラウザの localStorage に新しい順に残す
const HISTORY_KEY = 'searchHistory';
const HISTORY_MAX = 30;
// 入力の途中の語を残さないように、検索してから 2 秒、条件が変わらなければ残す
const HISTORY_DELAY = 2000;
// 前に残した語に続けて書き足しただけなら、この時間の内は前の分を置き換える
const HISTORY_MERGE_MS = 30000;
let historyTimer = null;

function searchHistory() {
  try {
    const list = JSON.parse(localStorage.getItem(HISTORY_KEY) || '[]');
    return Array.isArray(list) ? list.filter((x) => x && typeof x.hash === 'string') : [];
  } catch (e) {
    return [];
  }
}

function saveSearchHistory(list) {
  try {
    localStorage.setItem(HISTORY_KEY, JSON.stringify(list.slice(0, HISTORY_MAX)));
  } catch (e) {
    // 保存できなくても、検索はそのまま使える
  }
}

/** 検索で送った条件 sent（{ q, hash }）を履歴の先頭に足す。検索語が空なら足さない。条件に誤りが無いと分かってから呼ぶ（{@link runSearch}） */
function recordHistory(sent) {
  clearTimeout(historyTimer);
  const { q, hash } = sent;
  if (!q || !ui.generation) return;
  let list = searchHistory().filter((x) => x.hash !== hash);
  const last = list[0];
  if (last && Date.now() - last.at < HISTORY_MERGE_MS) {
    const lastQ = (new URLSearchParams(last.hash).get('q') || '').trim();
    if (q.startsWith(lastQ)) list = list.slice(1);
  }
  list.unshift({ hash, at: Date.now() });
  saveSearchHistory(list);
}

function scheduleHistory(sent) {
  clearTimeout(historyTimer);
  historyTimer = setTimeout(() => recordHistory(sent), HISTORY_DELAY);
}

/** 履歴の 1 件の、検索語のほかの指定と日時 */
function historyDetail(h, at) {
  const parts = [];
  const modes = { any: 'いずれかの語', regex: '正規表現' };
  if (modes[h.get('mode')]) parts.push(modes[h.get('mode')]);
  if (h.get('case') === '1') parts.push('大文字・小文字を区別');
  if (h.get('word') === '1') parts.push('単語単位');
  if (h.get('ids') === '1') parts.push('ID・ファイル名も検索');
  if (h.has('types')) parts.push((h.get('types') || 'なし').split(',').join('・') + ' だけ');
  const without = (h.get('without') || '').split(',');
  const sources = SOURCES.filter(([k]) => without.includes(k)).map(([, label]) => label);
  if (sources.length) parts.push(sources.join('・') + ' を除く');
  // 日時の無い履歴（壊れたデータや、手で書き換えたもの）は、日時を出さない
  if (Number.isFinite(at)) {
    const d = new Date(at);
    const pad = (n) => String(n).padStart(2, '0');
    const today = new Date().toDateString() === d.toDateString();
    parts.push(today ? `${pad(d.getHours())}:${pad(d.getMinutes())}` : `${d.getMonth() + 1}/${d.getDate()}`);
  }
  return parts.join('・');
}

/** 履歴のメニューを、履歴のボタンの下に出す。focus は、開いたあとにフォーカスを置く行の番号 */
function openHistory(focus = 0) {
  const list = searchHistory();
  if (!list.length) {
    toast('検索の履歴はまだありません。検索すると、ここに残ります。');
    // 最後の 1 件を消してメニューを閉じたときも、フォーカスを履歴のボタンに戻す
    $('history-btn').focus();
    return;
  }
  const items = list.map((x) => {
    const h = new URLSearchParams(x.hash);
    return {
      label: h.get('q') || '', ex: historyDetail(h, x.at),
      run: () => applyHistory(x.hash),
      remove: () => {
        saveSearchHistory(searchHistory().filter((y) => y.hash !== x.hash));
        closeMenu();
        openHistory(Math.max(0, Math.min(list.indexOf(x), list.length - 2)));
      },
    };
  });
  items.push(SEP, {
    label: '履歴をすべて消す',
    run: () => { saveSearchHistory([]); toast('検索の履歴を消しました'); },
  });
  const r = $('history-btn').getBoundingClientRect();
  openMenu({ title: '検索の履歴（新しい順。Delete キーで 1 件消す）', items }, r.left, r.bottom + 2);
  const rows = ctxMenu.querySelectorAll('.ctx-item');
  if (rows[focus]) rows[focus].focus();
}

/** 履歴の条件を検索欄と検索の指定に戻して検索し、その条件を履歴の先頭に移す */
function applyHistory(hash) {
  history.replaceState(null, '', location.pathname + '#' + hash);
  restoreHash();
  closeViewer();
  runSearch(true);
  $('q').focus();
}

function restoreHash() {
  const h = new URLSearchParams(location.hash.slice(1));
  $('q').value = h.get('q') || '';
  setMode(h.get('mode') || 'all');
  $('opt-case').checked = h.get('case') === '1';
  $('opt-word').checked = h.get('word') === '1';
  $('opt-ids').checked = h.get('ids') === '1';
  const types = h.has('types') ? h.get('types').split(',') : TYPES;
  for (const t of TYPES) setChip(typeChip(t), types.includes(t));
  const without = (h.get('without') || '').split(',');
  for (const [key] of SOURCES) setChip(sourceChip(key), !without.includes(key));
}

// ---------------------------------------------------------------- 一覧と詳細の幅

/** 一覧の欄（SQL の一覧、CRUD 表、列の使われ方の表、影響範囲）を広げるか */
function setResultsWide(wide) {
  document.body.classList.toggle('results-wide', wide);
  const b = $('results-widen');
  b.setAttribute('aria-label', '一覧を広げる');
  b.setAttribute('aria-pressed', String(wide));
  b.dataset.tip = wide ? '一覧を元の幅に戻す' : '一覧を広げる';
}

/** ソースのタブの下の欄（語の欄）の高さを、上の縁のドラッグで変える。高さはソースのタブに対する割合で覚える */
function initWordResize() {
  const handle = $('word-resize');
  const pane = $('source-pane');
  const saved = localStorage.getItem('wordPanelHeight');
  if (saved) pane.style.setProperty('--word-h', saved);
  handle.addEventListener('pointerdown', (ev) => {
    ev.preventDefault();
    handle.setPointerCapture(ev.pointerId);
    handle.classList.add('dragging');
    const box = pane.getBoundingClientRect();
    const move = (e) => {
      const pct = Math.max(15, Math.min(85, ((box.bottom - e.clientY) / box.height) * 100));
      pane.style.setProperty('--word-h', pct.toFixed(1) + '%');
    };
    const up = () => {
      handle.classList.remove('dragging');
      handle.removeEventListener('pointermove', move);
      localStorage.setItem('wordPanelHeight', pane.style.getPropertyValue('--word-h'));
    };
    handle.addEventListener('pointermove', move);
    handle.addEventListener('pointerup', up, { once: true });
  });
}

function initSplitter() {
  const splitter = $('splitter');
  const root = document.documentElement;
  setResultsWide(false);
  $('results-widen').addEventListener('click', () => setResultsWide(!document.body.classList.contains('results-wide')));
  const saved = localStorage.getItem('resultsWidth');
  if (saved) root.style.setProperty('--results-w', saved);
  const savedH = localStorage.getItem('resultsHeight');
  if (savedH) root.style.setProperty('--results-h', savedH);
  splitter.addEventListener('pointerdown', (ev) => {
    splitter.setPointerCapture(ev.pointerId);
    splitter.classList.add('dragging');
    const work = $('work').getBoundingClientRect();
    // 広げているあいだにドラッグしたら、広げるのをやめて、ドラッグで幅を決める
    if (document.body.classList.contains('results-wide')) setResultsWide(false);
    // 上下に並べているときは高さを、左右に並べているときは幅を変える
    const vertical = document.body.classList.contains('layout-v');
    const name = vertical ? '--results-h' : '--results-w';
    const move = (e) => {
      const pct = vertical
        ? Math.max(15, Math.min(80, ((e.clientY - work.top) / work.height) * 100))
        : Math.max(20, Math.min(75, ((e.clientX - work.left) / work.width) * 100));
      root.style.setProperty(name, pct.toFixed(1) + '%');
    };
    const up = () => {
      splitter.classList.remove('dragging');
      splitter.removeEventListener('pointermove', move);
      localStorage.setItem(vertical ? 'resultsHeight' : 'resultsWidth', getComputedStyle(root).getPropertyValue(name).trim());
    };
    splitter.addEventListener('pointermove', move);
    splitter.addEventListener('pointerup', up, { once: true });
  });
  splitter.addEventListener('dblclick', () => {
    if (document.body.classList.contains('layout-v')) resetSize('resultsHeight', '--results-h');
    else resetSize('resultsWidth', '--results-w');
  });
}

/** ドラッグで決めた欄の大きさをやめて、はじめの大きさに戻す */
function resetSize(key, property) {
  localStorage.removeItem(key);
  document.documentElement.style.removeProperty(property);
}

// ---------------------------------------------------------------- 初期化

function bindEvents() {
  $('folder-form').addEventListener('submit', (e) => { e.preventDefault(); startLoad($('folder').value); });
  $('browse').addEventListener('click', browseFolder);
  $('warnings-btn').addEventListener('click', () => showWarnings());
  $('notes-btn').addEventListener('click', () => showWarnings('notes'));
  $('settings-btn').addEventListener('click', showSettings);
  $('history-btn').addEventListener('click', () => openHistory());
  $('help-btn').addEventListener('click', () => {
    // showModal は中の最初のボタン（いちばん下の「閉じる」）にフォーカスを置き、そこまで動かして開くので、
    // 見出しにフォーカスを置き、先頭から見せる
    const dlg = $('help-dialog');
    dlg.showModal();
    dlg.querySelector('h2').focus();
    dlg.scrollTop = 0;
  });
  $('quit-btn').addEventListener('click', quit);
  $('export-btn').addEventListener('click', (e) => openExportMenu(e.currentTarget));
  $('settings-form').addEventListener('submit', saveSettings);
  for (const b of document.querySelectorAll('[data-preset]')) {
    b.addEventListener('click', () => { $('editor-command').value = b.dataset.preset; $('editor-command').focus(); });
  }
  for (const b of document.querySelectorAll('dialog [data-close]')) {
    b.addEventListener('click', () => b.closest('dialog').close());
  }

  $('q').addEventListener('input', () => scheduleSearch());
  $('q').addEventListener('keydown', (e) => {
    if (e.key === 'ArrowDown' && e.altKey) { e.preventDefault(); openHistory(); }
    else if (e.key === 'ArrowDown') { e.preventDefault(); moveSelection(1); }
    else if (e.key === 'ArrowUp') { e.preventDefault(); moveSelection(-1); }
    else if (e.key === 'Enter') { e.preventDefault(); runSearch(true); }
    else if (e.key === 'Escape' && $('q').value) { e.preventDefault(); $('q').value = ''; runSearch(); }
  });
  for (const b of $('mode').querySelectorAll('button')) {
    b.addEventListener('click', () => { setMode(b.dataset.mode); runSearch(); });
  }
  for (const id of ['opt-case', 'opt-word', 'opt-ids']) $(id).addEventListener('change', () => runSearch());
  bindChips($('types'));
  bindChips($('sources'));
  $('sort').addEventListener('change', () => {
    localStorage.setItem('sort', $('sort').value);
    if (ui.generation) runSearch();
  });

  $('results').addEventListener('keydown', (e) => {
    if (e.key === 'ArrowDown') { e.preventDefault(); moveSelection(1); }
    else if (e.key === 'ArrowUp') { e.preventDefault(); moveSelection(-1); }
    else if (e.key === 'Enter' && e.target === $('results')) {
      e.preventDefault();
      // 1 つずつ表示しているときは、選んだ文の詳細を表示する
      if (document.body.classList.contains('layout-one') && ui.selectedIdx !== null) select(ui.selectedIdx);
      else openFile();
    }
  });
  $('results').addEventListener('dblclick', (e) => { if (e.target.closest('li[data-idx]') && !e.target.closest('button')) openFile(); });

  for (const b of document.querySelectorAll('.tabs button')) {
    b.addEventListener('click', () => { ui.view = b.dataset.view; renderCode(true); });
  }
  $('opt-annotate').addEventListener('change', () => {
    localStorage.setItem('annotate', $('opt-annotate').checked ? '1' : '0');
    renderCode(true);
  });
  $('opt-wrap').addEventListener('change', () => {
    localStorage.setItem('wrap', $('opt-wrap').checked ? '1' : '0');
    $('code').classList.toggle('wrap', $('opt-wrap').checked);
    $('source-code').classList.toggle('wrap', $('opt-wrap').checked);
  });
  $('match-prev').addEventListener('click', () => gotoMark(ui.markPos - 1));
  $('match-next').addEventListener('click', () => gotoMark(ui.markPos + 1));
  $('open-btn').addEventListener('click', openFile);
  $('reveal-btn').addEventListener('click', revealFile);
  $('copy-btn').addEventListener('click', copyShownCode);

  for (const b of $('list-view').querySelectorAll('button[data-list]')) {
    b.addEventListener('click', () => {
      setListView(b.dataset.list);
      if (b.dataset.list === 'tables') loadTables();
      if (b.dataset.list === 'columns') loadColumns();
      if (b.dataset.list === 'impact') loadImpact();
    });
  }
  $('impact-copy').addEventListener('click', () => {
    if (ui.impact) copyText(impactMarkdown(ui.impact), '影響範囲の Markdown ');
  });
  $('impact-tests').addEventListener('change', () => {
    localStorage.setItem('impactTests', $('impact-tests').checked ? '1' : '0');
    renderImpact();
  });
  $('crud-filter').addEventListener('input', renderTables);
  for (const th of document.querySelectorAll('#crud th')) {
    sortableHeader(th, () => {
      const key = th.dataset.sort;
      ui.crudSort = { key, desc: ui.crudSort.key === key ? !ui.crudSort.desc : key !== 'name' };
      renderTables();
    });
  }
  $('colview-filter').addEventListener('input', renderColumns);
  $('colview-table').addEventListener('input', () => {
    clearTimeout(columnsTimer);
    columnsTimer = setTimeout(loadColumns, 200);
  });
  for (const th of document.querySelectorAll('#colview th')) {
    sortableHeader(th, () => {
      const key = th.dataset.sort;
      ui.colSort = { key, desc: ui.colSort.key === key ? !ui.colSort.desc : key !== 'name' };
      renderColumns();
    });
  }

  $('builder-btn').addEventListener('click', openBuilder);
  $('b-add-row').addEventListener('click', addBuilderRow);
  $('builder-form').addEventListener('submit', applyBuilder);
  $('source-open').addEventListener('click', openSourceInEditor);
  $('source-back').addEventListener('click', () => moveSourceHistory(-1));
  $('source-forward').addEventListener('click', () => moveSourceHistory(1));
  $('source-code').addEventListener('click', sourceClick);
  let outlineFrame = 0;
  $('source-code').addEventListener('scroll', () => {
    if (!outlineFrame) outlineFrame = requestAnimationFrame(() => { outlineFrame = 0; updateOutline(); });
  });
  $('source-outline').addEventListener('change', () => {
    const it = ui.src && sourceOutline(ui.src)[Number($('source-outline').value)];
    if (it) gotoSourceLine(it.line);
  });
  $('word-close').addEventListener('click', clearWord);
  // 「大きく表示」のボタンもタブの並びにあるので、data-pane のあるボタンだけをタブにする
  for (const b of $('pane-tabs').querySelectorAll('button[data-pane]')) {
    b.addEventListener('click', () => switchPane(b.dataset.pane));
  }
  document.addEventListener('keydown', sourceKeydown);
  $('d-more').addEventListener('click', () => openMenuUnder($('d-more'), $('d-id').actTarget));
  new ResizeObserver(markClippedNotes).observe($('d-analysis'));
  $('copy-id').addEventListener('click', () => { if (ui.detail) copyText(ui.detail.fullId, 'namespace.id '); });

  document.addEventListener('keydown', (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
      e.preventDefault();
      // 大きく表示しているあいだは検索欄を押せないので、閉じてから移る
      closeViewer();
      $('q').focus();
      $('q').select();
    } else if (e.key === 'F3') {
      e.preventDefault();
      gotoMark(ui.markPos + (e.shiftKey ? -1 : 1));
    }
  });
}

async function init() {
  initSourceChips();
  restoreHash();
  $('sort').value = localStorage.getItem('sort') || 'file';
  $('opt-annotate').checked = localStorage.getItem('annotate') !== '0';
  // 長い SQL の行を横にたどらなくてよいように、はじめは折り返す
  $('opt-wrap').checked = localStorage.getItem('wrap') !== '0';
  const savedView = localStorage.getItem('listView');
  // 読み込む前も、タブの選択を、選んでいた表に合わせる
  setListView(LIST_VIEWS.includes(savedView) ? savedView : 'statements');
  $('impact-tests').checked = localStorage.getItem('impactTests') === '1';
  bindEvents();
  initSplitter();
  initWordResize();
  initFilesPane();
  initTips();
  initContextMenu();
  initViewer();
  initLayout();

  let s;
  try {
    s = await refreshState();
  } catch (e) {
    toast(e.message, true);
    return;
  }
  // 起動するときにフォルダを渡すと、?load= に入る
  const load = new URLSearchParams(location.search).get('load');
  if (load) {
    history.replaceState(null, '', location.pathname + location.hash);
    $('folder').value = load;
    if (!s.loading) {
      await startLoad(load);
      return;
    }
  }
  if (s.loading) {
    setFolderValue(s.loadingFolder || '');
    showLoading(true, s.progress);
    await waitForLoad();
    // 前回のフォルダを読み込んでいる間に、ほかのフォルダを渡して開いたときは、続けてそのフォルダを読み込む
    if (load && normPath(load).toLowerCase() !== normPath(s.loadingFolder || '').toLowerCase()) {
      $('folder').value = load;
      await startLoad(load);
    }
    return;
  }
  setFolderValue(s.root || (s.recentFolders && s.recentFolders[0]) || '');
  ui.generation = s.generation || 0;
  if (ui.generation) {
    await runSearch();
  } else {
    renderEmpty();
  }
  // 読み込む前は、最初にすることのフォルダの欄にフォーカスを置く
  (ui.generation ? $('q') : $('folder')).focus();
}

init();

import { mount } from './assets/effects/fx.js';
import { mountAll, unmountAll } from './assets/moments/moments.js';


const landscape = document.querySelector('.landscape');
const header = document.querySelector('header');
window.addEventListener('scroll', () => header.classList.toggle('scrolled', window.scrollY > 4), { passive: true });
mount(landscape, 'painterly-landscape', {
  palette: { bg: '#161c1a', ink: '#e3e2da', accent: '#9fc7b8' },
  seed: 71, params: { horizon: .49, slope: 13, drift: 0, calm: .12, brush: .9, blur: .22, grain: .048 }
}).then(effect => effect.pause()).catch(() => landscape.classList.add('fallback'));

const icon = name => `<i aria-hidden="true" style="--icon:url('/assets/icons/${name}.svg')"></i>`;
const pageNames = { home: '模拟面试', resumes: '简历库', knowledge: '知识库', history: '面试记录', interview: '面试对话' };
const knowledgeTopics = ['Java', 'Spring', 'MySQL', 'Redis'];
const difficultyLevels = ['基础', '进阶', '挑战'];

const content = document.querySelector('#content');
const notice = document.querySelector('#notice');
const state = { data: null, busy: false, reportId: null, assessment: null };

const escape = value => String(value ?? '').replace(/[&<>"']/g, character =>
  ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[character]);
const date = value => new Intl.DateTimeFormat('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' }).format(new Date(value));

async function api(path, options = {}) {
  const headers = { 'X-Workspace-Client': 'interview-lab' };
  if (options.body && !(options.body instanceof FormData)) {
    headers['Content-Type'] = 'application/json';
    options.body = JSON.stringify(options.body);
  }
  const response = await fetch('/api' + path, { ...options, headers });
  if (!response.ok) {
    const error = await response.json().catch(() => ({}));
    throw Object.assign(new Error(error.message || '服务暂不可用，请稍后重试。'), { status: response.status });
  }
  return response.status === 204 ? undefined : response.json();
}

function showNotice(message, isError = false) {
  notice.textContent = message;
  notice.hidden = !message;
  notice.classList.toggle('error', isError);
}

function page() {
  const [name, id] = location.hash.slice(1).split('/');
  return { name: Object.hasOwn(pageNames, name) ? name : 'home', id };
}


function report(value) {
  const group = (title, items) => `<div><h3>${title}</h3><ul>${items.map(item => `<li>${escape(item)}</li>`).join('')}</ul></div>`;
  return `<article class="report paper">
    <div class="summary"><strong>${value.score}<small> / 100</small></strong><p>${escape(value.summary)}</p></div>
    <div class="columns">${group('优势', value.strengths)}${group('改进建议', value.improvements)}</div>
  </article>`;
}

const taskLabels = { PENDING: '排队中', RUNNING: '处理中', RETRY_WAIT: '等待重试', FAILED: '处理失败' };
const watchers = new Map();

function taskStatus(task) {
  const label = task.error && task.status === 'FAILED' ? task.error : taskLabels[task.status];
  const retry = task.status === 'FAILED'
    ? `<button type="button" class="btn secondary" data-retry="${escape(task.id)}">重试</button>` : '';
  return `<span role="status">${escape(label)}</span> ${retry}`;
}

function watchTasks() {
  const items = [...state.data.interviews, ...state.data.knowledge];
  const pending = items.filter(item => item.task && item.task.status !== 'FAILED').slice(0, 3);
  for (const [id, stop] of watchers) {
    if (!pending.some(item => item.id === id)) stop();
  }
  for (const item of pending) {
    if (!watchers.has(item.id)) watchTask(item.id);
  }
}

function watchTask(id) {
  let stream;
  let timer;
  let refreshing = false;
  const stop = () => {
    stream?.close();
    clearInterval(timer);
    watchers.delete(id);
  };
  watchers.set(id, stop);

  function fallback() {
    if (watchers.get(id) !== stop) return;
    timer ??= setInterval(async () => {
      try {
        await receive(await api('/tasks/' + id));
      } catch (error) {
        if (error.status === 404) {
          stop();
          state.data.interviews = state.data.interviews.filter(item => item.id !== id);
          if (page().name === 'history' || page().id === id) render();
          watchTasks();
        }
      }
    }, 3000);
  }

  async function receive(task) {
    if (watchers.get(id) !== stop || refreshing) return;
    if (state.busy) return fallback();
    const interview = state.data.interviews.find(item => item.id === id);
    const document = state.data.knowledge.find(item => item.id === id);
    const item = interview || document;
    if (!item) return stop();
    if (task.status !== 'SUCCESS' && task.status === item.task?.status) return;
    refreshing = true;
    try {
      if (task.status === 'SUCCESS') {
        const result = await api(interview ? '/interviews/' + id : '/knowledge/' + id);
        if (watchers.get(id) !== stop) return;
        Object.assign(item, result);
      } else {
        item.task = task;
      }
      if (task.status === 'SUCCESS' || task.status === 'FAILED') stop();
      const {name, id: current} = page();
      if (interview && (name === 'history' || (name === 'interview' && current === id))) render();
      if (document && name === 'knowledge') {
        const target = content.querySelector(`[data-document-status="${id}"]`);
        if (target) target.innerHTML = documentStatus(document);
      }
      if (name === 'home') {
        updateKnowledgeTopics();
        const badge = content.querySelector(`[data-report-status="${id}"]`);
        if (badge) badge.textContent = interviewStatus(item);
      }
      watchTasks();
    } catch {
      fallback();
    } finally {
      refreshing = false;
    }
  }

  if (!window.EventSource) return fallback();
  stream = new EventSource('/api/tasks/' + id + '/events');
  stream.onmessage = event => {
    clearInterval(timer);
    timer = undefined;
    void receive(JSON.parse(event.data));
  };
  stream.onerror = fallback;
}

function interviewStatus(item) {
  if (item.report) return item.report.score + ' 分';
  return item.task ? taskLabels[item.task.status] : '继续面试';
}

function documentStatus(doc) {
  if (doc.task) return taskStatus(doc.task);
  return doc.searchable ? '可用于出题' : '需用当前模型重新上传';
}

function historyList(items, allowDelete = false) {
  if (!items.length) return `<div class="empty">${icon('history')}还没有面试记录<a href="#home">开始一次练习</a></div>`;
  return items.map(item => {
    const id = escape(item.id);
    const role = escape(item.role);
    const link = `<a class="row" href="#interview/${id}">
      ${icon('messages-square')}<div><strong>${role}</strong>
      <small>${date(item.createdAt)} · ${item.difficulty} · ${item.revision}/${item.questionLimit} 题</small></div>
      <span data-report-status="${id}">${interviewStatus(item)}</span>${icon('chevron-right')}</a>`;
    return allowDelete ? `<div class="history-record">${link}
      <button type="button" class="delete-record" data-delete-interview="${id}" aria-label="删除 ${role} 的面试记录">删除</button>
    </div>` : link;
  }).join('');
}

function uploadInput(label) {
  return `<div class="upload"><button type="button" data-upload>${icon('upload')}${label}
    </button><input hidden type="file" name="file" accept=".pdf,.txt" aria-label="${label}">
  </div>`;
}

function home() {
  const { resumes, interviews } = state.data;
  const roles = ['Java 后端开发', '前端开发', '产品经理', '算法工程师'];
  return `<section class="hero" id="home" data-enter><div class="wrap"><div class="setup">
    <h1 data-moment="liquid-type" data-moment-opts='{"strength":0.4}' data-enter-whole>今天想练哪个岗位？</h1>
    <p class="lead">每场 3 至 8 题，结束后可查看评分和改进建议。</p>
    <form id="start-form" class="app-frame paper hero__window" data-visual>
      <label for="role">目标岗位</label>
      <div class="role-field">${icon('briefcase-business')}<input id="role" required maxlength="100" name="role" placeholder="输入岗位名称，或从下方选择" autocomplete="off"></div>
      <div class="presets">${roles.map(role => `<button type="button" data-role="${role}">${role}</button>`).join('')}</div>
      <div class="settings">
        <fieldset><legend>面试难度</legend><div class="segments">${difficultyLevels.map(level =>
          `<label><input type="radio" name="difficulty" value="${level}" ${level === '进阶' ? 'checked' : ''}><span>${level}</span></label>`).join('')}</div></fieldset>
        <div><label for="count">题目数量</label><div class="stepper">
          <button type="button" data-step="-1" aria-label="减少题目">${icon('minus')}</button>
          <input id="count" name="questionLimit" value="5" readonly aria-live="polite">
          <button type="button" data-step="1" aria-label="增加题目">${icon('plus')}</button>
        </div></div>
      </div>
      <div class="resume-field">${icon('file-text')}
        <label for="resume">关联简历</label>
        <select id="resume" name="resumeId" aria-label="关联简历"><option value="">不使用简历</option>${resumes.map(item =>
          `<option value="${escape(item.id)}">${escape(item.filename)}</option>`).join('')}</select>${icon('chevron-down')}
        ${uploadInput('上传简历')}
      </div>
      ${state.data.mode === 'openai' ? `<div class="knowledge-field">
        <label for="knowledge-topic">出题依据</label>
        <select id="knowledge-topic" name="knowledgeTopic"></select>
        <a href="#knowledge">管理知识库</a>
      </div>` : ''}
      <button class="btn primary" type="submit">开始面试 ${icon('arrow-right')}</button>
    </form>
    ${interviews.length ? `<div class="recent"><div class="section-title"><h2>最近练习</h2><a href="#history">全部记录 ${icon('arrow-right')}</a></div>${historyList(interviews.slice(0, 3))}</div>` : ''}
  </div></div></section>`;
}

function resumes() {
  const items = state.data.resumes;
  const selected = items.find(item => item.id === state.reportId);
  return `<div class="section-title"><h1>简历库</h1>${uploadInput('上传简历')}</div>
    <p class="lead">支持带文字的 PDF 和 UTF-8 TXT，文件不超过 5 MB。</p>
    <div class="paper">${items.length ? items.map(item => `<div class="row">
      ${icon('file-text')}<div><strong>${escape(item.filename)}</strong><small>${date(item.createdAt)}</small></div>
      <a href="/api/resumes/${escape(item.id)}/file" download aria-label="下载 ${escape(item.filename)}">${icon('download')}</a>
      <button class="btn secondary" data-open-assessments="${escape(item.id)}">AI 评估</button></div>`).join('')
      : `<div class="empty">${icon('file-text')}上传第一份简历后，就能针对项目经历练习。</div>`}</div>
    ${state.assessment ? assessmentPanel(items.find(item => item.id === state.assessment.resumeId)) : ''}
    ${selected?.analysis ? `<h2 class="report-title">简历分析 · ${escape(selected.filename)}</h2>${report(selected.analysis)}` : ''}`;
}

function assessmentPanel(resume) {
  if (!resume) return '';
  const { entries, current } = state.assessment;
  return `<h2 class="report-title">简历评估 · ${escape(resume.filename)}</h2>
    <div class="paper">
      <form id="resume-assessment-form" data-requires-ai>
        <div class="knowledge-field">
          <label for="resume-target-level">Java 后端目标级别</label>
          <select id="resume-target-level" name="targetLevel">
            ${['初级', '中级', '高级'].map(level => `<option${level === (current?.entry.targetLevel ?? '中级') ? ' selected' : ''}>${level}</option>`).join('')}
          </select>
          <button class="btn primary" type="submit">${entries.length ? '重新评估' : '生成评估'}</button>
        </div>
        ${state.data.mode !== 'openai' ? '<p class="knowledge-status">启用 AI 模式后可以生成评估，已有报告仍可查看。</p>' : ''}
      </form>
      ${entries.length ? `<div class="knowledge-field">
        <label for="assessment-history">评估历史</label>
        <select id="assessment-history">${entries.map(entry => `<option value="${escape(entry.id)}"${entry.id === current?.entry.id ? ' selected' : ''}>
          ${date(entry.createdAt)} · ${escape(entry.targetLevel)} · ${entry.score} 分</option>`).join('')}</select>
      </div>` : ''}
      <button class="btn secondary" data-analyze="${escape(resume.id)}">${resume.analysis ? '查看快速分析' : '快速分析'}</button>
    </div>
    ${current ? assessmentReport(current.report) : ''}`;
}

function assessmentReport(result) {
  const hasSource = result.suggestions.some(item => item.source);
  return `<article class="paper">
    <div class="summary"><strong>${result.score}<small> / 100</small></strong><p>${escape(result.summary)}</p></div>
    <dl class="assessment-scores">${result.dimensions.map(item =>
      `<div><dt>${escape(item.label)} · ${item.score} / ${item.maxScore}</dt><dd>${escape(item.reason)}</dd></div>`).join('')}</dl>
    <h2>修改建议</h2>
    ${hasSource ? '' : '<p class="knowledge-status">知识库依据不足，本次按简历内容和目标级别评估。</p>'}
    ${result.suggestions.map(item => `<div class="review">
      <p><strong>原文</strong>　${escape(item.original || '该内容在简历中缺失')}</p>
      <p><strong>问题</strong>　${escape(item.issue)}</p>
      <p><strong>建议改写</strong>　${escape(item.rewrite)}</p>
      ${item.source ? `<details class="knowledge-source">
        <summary>知识库依据 · ${escape(item.source.filename)} · ${escape(item.source.location)}</summary>
        <p>${escape(item.source.excerpt)}</p>
        <a href="/api/knowledge/${escape(item.source.documentId)}/file" download>下载原文</a>
      </details>` : '<p class="knowledge-status">这条建议依据简历内容。</p>'}
    </div>`).join('')}
  </article>`;
}

function knowledgePage() {
  const ai = state.data.mode === 'openai';
  const documents = state.data.knowledge ?? [];
  return `<h1>Java 后端知识库</h1>
    <p class="lead">上传学习资料后，可按主题和难度开启知识库面试。</p>
    <form id="knowledge-form" class="paper" data-requires-ai>
      ${ai ? '' : '<p class="knowledge-status">配置聊天和嵌入模型后即可上传并索引资料。</p>'}
      <div class="knowledge-options">
        <label>主题<select name="topic">${knowledgeTopics.map(topic => `<option>${topic}</option>`).join('')}</select></label>
        <label>难度<select name="difficulty">${difficultyLevels.map(level => `<option>${level}</option>`).join('')}</select></label>
      </div>
      <label for="knowledge-file">资料文件</label>
      <input id="knowledge-file" type="file" name="file" required accept=".md,.markdown,.txt,.doc,.docx,.pdf"
        aria-describedby="knowledge-formats">
      <p id="knowledge-formats">支持 Markdown、TXT、Word 和带文字的 PDF，单个文件不超过 5 MB。</p>
      <button class="btn primary" type="submit">上传并索引 ${icon('upload')}</button>
    </form>
    <div class="paper"><h2>已上传资料</h2>
      ${documents.length ? documents.map(doc => `<div class="row">
        ${icon('file-text')}<div><strong>${escape(doc.filename)}</strong>
        <small>${escape(doc.topic)} · ${escape(doc.difficulty)} · <span data-document-status="${escape(doc.id)}">${documentStatus(doc)}</span></small></div>
        <a href="/api/knowledge/${escape(doc.id)}/file" download aria-label="下载 ${escape(doc.filename)}">${icon('download')}</a>
      </div>`).join('') : '<p class="knowledge-status">还没有知识资料。</p>'}</div>`;
}

function reviewAnswer(turn, index, review) {
  return `<article>
    <h3>${index + 1}. ${escape(turn.question)}</h3>
    <p>${escape(turn.answer)}</p>
    ${review ? `<div class="review">
      <strong>本题 ${review.score} / 100 分</strong>
      <p>评分依据　${escape(review.evidence)}</p>
      <p>改进建议　${escape(review.suggestion)}</p>
    </div>` : ''}
    ${turn.source ? `<details class="knowledge-source">
      <summary>考点来源 · ${escape(turn.source.filename)} · ${escape(turn.source.location)}</summary>
      <p>${escape(turn.source.excerpt)}</p>
      <a href="/api/knowledge/${escape(turn.source.documentId)}/file" download>下载原文</a>
    </details>` : ''}
  </article>`;
}

function interview(item) {
  const answered = item.turns.filter(turn => turn.answer !== null);
  const current = item.turns.at(-1);
  return `<a class="back" href="#history">${icon('arrow-left')} 面试记录</a>
    <div class="section-title"><h1>${escape(item.role)}</h1><span>${item.difficulty} · ${item.report ? '已完成' : item.task ? '已提交' : '第 ' + item.turns.length + ' / ' + item.questionLimit + ' 题'}</span></div>
    ${item.report ? report(item.report) : item.task ? `<div class="paper">
      <h2>面试报告</h2>${taskStatus(item.task)}
      <p>回答已保存，可稍后从面试记录查看报告。</p></div>` : `<form id="answer-form" class="paper">
      <progress value="${answered.length}" max="${item.questionLimit}" aria-label="已回答题数"></progress>
      <h2>${escape(current.question)}</h2>
      <label for="answer">我的回答</label>
      <textarea id="answer" required name="answer" maxlength="2000" rows="6" placeholder="写下你的思路和具体例子…"></textarea>
      <div class="section-title"><output for="answer">0 / 2000</output>
      <button class="btn primary" type="submit">${item.turns.length === item.questionLimit ? '提交并生成报告' : '提交回答'} ${icon('arrow-right')}</button></div>
    </form>`}
    ${answered.length ? `<details class="paper" ${item.report ? 'open' : ''}>
      <summary>${item.report?.reviews?.length ? '逐题评分' : '已回答的问题'}（${answered.length}）</summary>
      ${answered.map((turn, index) => reviewAnswer(turn, index, item.report?.reviews?.[index])).join('')}
    </details>` : ''}`;
}

function render({ focus = false } = {}) {
  if (!state.data) return;
  const { name, id } = page();
  unmountAll(content);
  document.title = pageNames[name] + ' · 面试实验室';
  document.body.dataset.view = name;
  document.querySelector('#mode').textContent = state.data.mode === 'openai' ? 'AI 模式' : '演示模式';
  document.querySelectorAll('[data-page]').forEach(link => {
    if (link.dataset.page === (name === 'interview' ? 'history' : name)) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  });
  let layout;
  if (name === 'home') {
    content.innerHTML = home();
    void mountAll(content);
  } else {
    if (name === 'resumes') layout = resumes();
    if (name === 'knowledge') layout = knowledgePage();
    if (name === 'history') layout = `<div class="section-title"><h1>面试记录</h1>
      ${state.data.interviews.length ? '<a href="#home">开始新面试</a>' : ''}</div>
      <div class="paper">${historyList(state.data.interviews, true)}</div>`;
    if (name === 'interview') {
      const item = state.data.interviews.find(entry => entry.id === id);
      layout = item ? interview(item) : '<h1>未找到面试记录</h1><a href="#history">返回面试记录</a>';
    }
    content.innerHTML = `<section class="page"><div class="wrap">${layout}</div></section>`;
  }
  updateKnowledgeTopics();
  if (focus) {
    window.scrollTo(0, 0);
  }
  setBusy(state.busy);
  watchTasks();
}

function setBusy(busy) {
  content.querySelectorAll('button, input, select, textarea').forEach(control => {
    control.disabled = busy || (control.closest('[data-requires-ai]') && state.data.mode !== 'openai');
  });
  const count = content.querySelector('#count');
  if (count && !busy) {
    content.querySelector('[data-step="-1"]').disabled = Number(count.value) <= 3;
    content.querySelector('[data-step="1"]').disabled = Number(count.value) >= 8;
  }
}

function updateKnowledgeTopics(preferred) {
  const form = content.querySelector('#start-form');
  const select = form?.elements.knowledgeTopic;
  if (!select) return;
  const selected = preferred ?? select.value;
  const topics = knowledgeTopics.filter(topic => (state.data.knowledge ?? []).some(doc =>
    doc.searchable && doc.topic === topic && doc.difficulty === form.elements.difficulty.value));
  select.innerHTML = '<option value="">按岗位出题</option>' + topics.map(topic =>
    `<option value="${topic}">知识库 · ${topic}</option>`).join('');
  select.value = topics.includes(selected) ? selected : '';
  syncKnowledgeRole(form);
}

function syncKnowledgeRole(form) {
  const role = form.elements.role;
  role.readOnly = Boolean(form.elements.knowledgeTopic?.value);
  if (role.readOnly) {
    role.value = 'Java 后端';
    role.dispatchEvent(new Event('input', { bubbles: true }));
  }
}

document.querySelector('.skip').addEventListener('click', event => {
  event.preventDefault();
  content.focus();
});

content.addEventListener('input', event => {
  if (event.target.id === 'answer') {
    content.querySelector('output').textContent = event.target.value.length + ' / 2000';
  }
  if (event.target.id === 'role') {
    content.querySelectorAll('[data-role]').forEach(button => {
      button.setAttribute('aria-pressed', String(button.dataset.role === event.target.value));
    });
  }
});

content.addEventListener('click', event => {
  const upload = event.target.closest('[data-upload]');
  if (upload) upload.nextElementSibling.click();
  const preset = event.target.closest('[data-role]');
  if (preset) {
    const role = content.querySelector('#role');
    if (role.readOnly) return;
    role.value = preset.dataset.role;
    role.dispatchEvent(new Event('input', { bubbles: true }));
  }
  const step = event.target.closest('[data-step]');
  if (step) {
    const count = content.querySelector('#count');
    count.value = Number(count.value) + Number(step.dataset.step);
    setBusy(false);
  }
});

content.addEventListener('change', async event => {
  if (event.target.id === 'assessment-history') {
    const assessment = state.assessment;
    await run('正在加载评估…', async () => {
      try {
        assessment.current = await api(`/resumes/${assessment.resumeId}/assessments/${event.target.value}`);
      } catch (error) {
        event.target.value = assessment.current.entry.id;
        throw error;
      }
    });
    return;
  }
  const form = content.querySelector('#start-form');
  if (event.target === form?.elements.knowledgeTopic) syncKnowledgeRole(form);
  if (event.target.name === 'difficulty' && event.target.form === form) updateKnowledgeTopics();
  if (event.target.id === 'knowledge-file') return;
  const file = event.target.files?.[0];
  if (!file || state.busy) return;
  event.target.value = '';
  const data = new FormData();
  data.append('file', file);
  const draft = form && new FormData(form);
  let uploaded;
  await run('正在上传简历…', async () => {
    uploaded = await api('/resumes', { method: 'POST', body: data });
    state.data.resumes.unshift(uploaded);
    state.reportId = null;
    state.assessment = null;
  });
  const updated = content.querySelector('#start-form');
  if (uploaded && updated && draft) {
    for (const field of ['role', 'difficulty', 'questionLimit']) {
      updated.elements.namedItem(field).value = draft.get(field);
    }
    updated.elements.resumeId.value = uploaded.id;
    updateKnowledgeTopics(draft.get('knowledgeTopic'));
    updated.elements.role.dispatchEvent(new Event('input', { bubbles: true }));
    setBusy(false);
  }
});

async function run(message, action) {
  if (state.busy) return;
  state.busy = true;
  setBusy(true);
  content.setAttribute('aria-busy', 'true');
  showNotice(message);
  try {
    await action();
    showNotice('');
    render();
    if (page().name === 'interview') window.scrollTo(0, 0);
    if (page().name === 'resumes') content.querySelector('.report-title')?.scrollIntoView({block: 'center'});
  } catch (error) {
    showNotice(error.message, true);
  } finally {
    state.busy = false;
    content.removeAttribute('aria-busy');
    setBusy(false);
  }
}

function updateInterview(item) {
  const index = state.data.interviews.findIndex(entry => entry.id === item.id);
  if (index < 0) state.data.interviews.unshift(item);
  else state.data.interviews[index] = item;
}

async function navigate() {
  if (!state.data) return;
  const { name, id } = page();
  if (name === 'interview' && /^[0-9a-f-]{36}$/.test(id) &&
      !state.data.interviews.some(item => item.id === id)) {
    try {
      updateInterview(await api('/interviews/' + id));
    } catch (error) {
      if (page().id === id) showNotice(error.message, true);
    }
  }
  render({ focus: true });
}

content.addEventListener('submit', event => {
  event.preventDefault();
  const form = event.target;
  const data = new FormData(form);
  if (form.id === 'resume-assessment-form') run('正在检索知识库并评估简历…', async () => {
    const assessment = state.assessment;
    const result = await api(`/resumes/${assessment.resumeId}/assessments`, {
      method: 'POST', body: { targetLevel: data.get('targetLevel') }
    });
    assessment.entries.unshift(result.entry);
    assessment.current = result;
  });
  if (form.id === 'knowledge-form') run('正在上传资料…', async () => {
    const document = await api('/knowledge', { method: 'POST', body: data });
    state.data.knowledge = [document, ...(state.data.knowledge ?? [])];
  });
  if (form.id === 'start-form') run('正在准备第一道题…', async () => {
    data.delete('file');
    const input = Object.fromEntries(data);
    if (!input.knowledgeTopic) delete input.knowledgeTopic;
    input.questionLimit = Number(input.questionLimit);
    const item = await api('/interviews', { method: 'POST', body: input });
    updateInterview(item);
    location.hash = 'interview/' + item.id;
  });
  if (form.id === 'answer-form') run('正在处理你的回答…', async () => {
    const item = state.data.interviews.find(entry => entry.id === page().id);
    try {
      updateInterview(await api('/interviews/' + item.id + '/answers', {
        method: 'POST', body: { revision: item.revision, answer: data.get('answer') }
      }));
    } catch (error) {
      if (error.status === 409) {
        updateInterview(await api('/interviews/' + item.id));
        render();
      }
      throw error;
    }
  });
});

content.addEventListener('click', event => {
  const retry = event.target.closest('[data-retry]');
  if (retry) {
    const id = retry.dataset.retry;
    return run('正在重新提交…', async () => {
      const item = [...state.data.interviews, ...state.data.knowledge].find(entry => entry.id === id);
      item.task = await api('/tasks/' + id + '/retry', {method: 'POST'});
    });
  }
  const deletion = event.target.closest('[data-delete-interview]');
  if (deletion) {
    const id = deletion.dataset.deleteInterview;
    const item = state.data.interviews.find(interview => interview.id === id);
    if (!item || state.busy || !window.confirm(`删除「${item.role}」的这次面试记录？问答和评分报告将一并删除，且无法恢复。`)) return;
    run('正在删除面试记录…', async () => {
      try {
        await api('/interviews/' + encodeURIComponent(id), { method: 'DELETE' });
      } catch (error) {
        if (error.status !== 404) throw error;
      }
      state.data.interviews = state.data.interviews.filter(interview => interview.id !== id);
    });
    return;
  }
  const open = event.target.closest('[data-open-assessments]');
  if (open) {
    const resumeId = open.dataset.openAssessments;
    run('正在加载简历评估历史…', async () => {
      const path = `/resumes/${resumeId}/assessments`;
      const entries = await api(path);
      const current = entries.length ? await api(path + '/' + entries[0].id) : null;
      state.reportId = null;
      state.assessment = { resumeId, entries, current };
    });
    return;
  }
  const button = event.target.closest('[data-analyze]');
  if (!button) return;
  run('正在准备简历反馈…', async () => {
    const index = state.data.resumes.findIndex(item => item.id === button.dataset.analyze);
    const item = state.data.resumes[index];
    state.data.resumes[index] = item.analysis ? item : await api('/resumes/' + item.id + '/analysis', { method: 'POST' });
    state.reportId = item.id;
  });
});

window.addEventListener('hashchange', () => {
  if (!state.busy) showNotice('');
  void navigate();
});
try {
  state.data = await api('/workspace');
  await navigate();
  void import("./assets/motion/motion.js");
} catch (error) {
  showNotice(error.message, true);
  content.innerHTML = '<button class="secondary" id="retry">重新加载</button>';
  document.querySelector('#retry').addEventListener('click', () => location.reload());
}

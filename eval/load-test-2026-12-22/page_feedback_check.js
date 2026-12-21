// Behaviour check of the chat page's feedback code (src/main/resources/static/index.html) against a minimal stub of the DOM.
// Run from the project root:   node eval/load-test-2026-12-22/page_feedback_check.js
// Optional argument: another copy of the page (used to run it against the page as it was before the fix).
// It loads the page's own <script>, calls renderFinal() with the final event of an answer, and clicks the buttons with a fake fetch.
// No dependencies; it does not start the application. ChatPageFeedbackTest is the static guard that runs in the build.
const fs = require('fs');
const vm = require('vm');

class El {
  constructor(tag) { this.tag = tag; this.children = []; this._text = ''; this.className = ''; this.scrollTop = 0; this.scrollHeight = 0; }
  get textContent() { return this._text + this.children.map(c => c.textContent).join(''); }
  set textContent(v) { this._text = String(v); this.children = []; }   // like a real element: setting text removes the children
  append(...n) { for (const c of n) this.children.push(typeof c === 'string' ? Object.assign(new El('#text'), { _text: c }) : c); }
  appendChild(c) { this.children.push(c); return c; }
  replaceChildren(...n) { this._text = ''; this.children = []; this.append(...n); }
  addEventListener() {}
  find(pred, out = []) { if (pred(this)) out.push(this); this.children.forEach(c => c.find(pred, out)); return out; }
}
const byId = {};
const document = {
  getElementById: id => byId[id] || (byId[id] = Object.assign(new El('div'), { value: '' })),
  createElement: tag => new El(tag),
};

const html = fs.readFileSync(process.argv[2] || 'src/main/resources/static/index.html', 'utf8');
const script = html.slice(html.indexOf('<script>') + 8, html.lastIndexOf('</script>'));
let nextFetch;                                   // what the fake fetch does next
const calls = [];
const ctx = vm.createContext({ document, window: {}, fetch: async (url, opt) => { calls.push(url); return nextFetch(); }, console });
vm.runInContext(script, ctx);
const renderFinal = vm.runInContext('renderFinal', ctx);

let failed = 0;
function check(name, ok) { console.log((ok ? 'PASS ' : 'FAIL ') + name); if (!ok) failed++; }
const final = (extra) => Object.assign({ conversationId: 'c1', messageId: 'm1', latencyMs: 12, grounded: true, citations: [] }, extra);
const feedbackBox = meta => meta.find(e => e.className === 'fb')[0];
const buttons = meta => meta.find(e => e.tag === 'button');
// A click handler that throws is a defect too (in a browser it is an unhandled promise rejection and the customer sees nothing).
async function click(b) { try { await b.onclick(); return true; } catch (e) { return false; } }

(async () => {
  // 1. a stored answer: two buttons, and "Thanks" only after an OK response
  let meta = new El('div'); renderFinal(meta, final({ stored: true }));
  check('stored answer: feedback box with two buttons', feedbackBox(meta) && buttons(meta).length === 2);
  nextFetch = async () => ({ ok: true, status: 200 });
  await click(buttons(meta)[0]);
  check('stored answer, server OK: says thanks', feedbackBox(meta).textContent === 'Thanks for the feedback.' && calls.at(-1) === '/v1/feedback');

  // 2. the server refuses (400 unknown messageId, 403, 429, 5xx): no thanks, a failure message, buttons still there to retry
  meta = new El('div'); renderFinal(meta, final({ stored: true }));
  nextFetch = async () => ({ ok: false, status: 400 });
  await click(buttons(meta)[1]);
  const t = feedbackBox(meta).textContent;
  check('server answered 400: no thanks', !t.includes('Thanks'));
  check('server answered 400: tells the customer it was not saved', t.includes('Could not save your feedback'));
  check('server answered 400: the buttons are still there', buttons(meta).length === 2);

  // 3. the network fails
  meta = new El('div'); renderFinal(meta, final({ stored: true }));
  nextFetch = async () => { throw new Error('offline'); };
  const survived = await click(buttons(meta)[0]);
  check('network error: the click handler does not throw', survived);
  check('network error: no thanks, failure shown', !feedbackBox(meta).textContent.includes('Thanks') && feedbackBox(meta).textContent.includes('Could not save'));

  // 4. a failure, then a retry that works
  nextFetch = async () => ({ ok: true, status: 200 });
  await click(buttons(meta)[0]);
  check('retry after a failure that works: thanks, failure text gone', feedbackBox(meta).textContent === 'Thanks for the feedback.');

  // 5. an answer that was not stored: no feedback box, no buttons, and the warning badge is shown
  meta = new El('div'); renderFinal(meta, final({ stored: false }));
  check('stored:false: no feedback box', feedbackBox(meta) === undefined);
  check('stored:false: no buttons', buttons(meta).length === 0);
  check('stored:false: the "could not be saved" badge is shown', meta.textContent.includes('this answer could not be saved'));

  // 6. a server that does not send the flag at all (older build): treated as stored, buttons shown
  meta = new El('div'); renderFinal(meta, final({}));
  check('no stored field: buttons shown, no warning', buttons(meta).length === 2 && !meta.textContent.includes('could not be saved'));

  console.log(failed ? `\n${failed} FAILED` : '\nall passed');
  process.exit(failed ? 1 : 0);
})();

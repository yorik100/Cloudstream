// Run from Frembed/: node tests/test_cs3d_popup_bridge.js
const fs = require('node:fs');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const base = 'src/main/kotlin/com/frembed/cloudstream/';
const kt = fs.readFileSync(base+'FrembedVipPopupBridge.kt','utf8');
const mainJs = kt.match(/val mainJs = """([\s\S]*?)"""\.trimIndent\(\)/)?.[1];
const childJs = kt.match(/val childJs = """([\s\S]*?)"""\.trimIndent\(\)/)?.[1];
assert.ok(mainJs && childJs);
function page() {
  const listeners = {};
  const href = 'https://frembed.cv/tv-show/86031';
  const window = { location: new URL(href), open(){throw new Error('native window.open should never be called');} };
  const document = {addEventListener(type, cb){listeners[type] = cb;}};
  const context = vm.createContext({window,document,URL,location:window.location});
  return {context,window,listeners};
}
{
  const {context,window,listeners}=page();
  assert.equal(vm.runInContext(mainJs,context),true);
  // Regression: a standalone hook immediately followed by a parenthesized
  // scan expression must not be interpreted as calling the returned boolean.
  assert.equal(vm.runInContext(mainJs+';\n(typeof window.__frembedVipOpenEnabled === "boolean" ? true : false)',context),true);
  assert.equal(window.open('https://frembed.cv/unlock'),null,'no VIP stage -> no popup');
  window.__frembedVipOpenEnabled=true;
  const p = window.open('/vip/unlock?token=internal-only');
  assert.ok(p);
  assert.deepEqual([...window.__frembedVipPopupRequests],['https://frembed.cv/vip/unlock?token=internal-only']);
  assert.equal(window.open('https://ads.example/evil'),null,'cross host popup blocked');
  assert.equal(window.open('http://frembed.cv/unsafe'),null,'non https popup blocked');
  const blank=window.open('about:blank');
  blank.location.href='https://frembed.cv/vip/unlock-next';
  assert.equal(window.__frembedVipPopupRequests.length,2,'blank popup then assigned URL');
  assert.equal(vm.runInContext(mainJs,context),true,'idempotent hook');
  assert.equal(window.__frembedVipPopupRequests.length,2);
  let prevented=false;
  listeners.click({target:{closest(sel){return {href:'https://frembed.cv/vip/anchor'};}},preventDefault(){prevented=true;},stopImmediatePropagation(){}});
  assert.ok(prevented,'same-host target blank captured');
  assert.equal(window.__frembedVipPopupRequests.length,3);
}
{
  const {context,window,listeners}=page();
  vm.runInContext(childJs,context);
  assert.equal(window.open('https://ads.example/evil'),null);
  assert.equal(window.__frembedVipBlockedPopups,1);
  let stopped=false;
  listeners.click({target:{closest(){return {href:'https://ads.example/evil'};}},preventDefault(){stopped=true;},stopImmediatePropagation(){}});
  assert.equal(stopped,true);
  assert.equal(window.__frembedVipBlockedPopups,2);
  vm.runInContext(childJs,context);
  assert.equal(window.__frembedVipBlockedPopups,2,'idempotent child hook');
}
const code = fs.readFileSync(base+'FrembedVipWebView.kt','utf8');
assert.ok(code.includes('openUnlockWindow(manualUrl = url)'));
assert.ok(code.includes('FrembedVipPopupBridge.mainJs'));
assert.ok(code.includes('FrembedVipPopupBridge.childJs'));
assert.ok(code.includes('popup.loadUrl(manualUrl)'));
assert.ok(code.includes('return false\n') && code.includes('Nouvelle fenêtre refusée'));
assert.ok(!code.includes('return openUnlockWindow(message'));
assert.ok(!code.includes('if (desktopBrowser) FrembedVipPopupBridge'));
assert.ok(!code.includes('val captureCall = if'));
assert.ok(!code.includes('WebViewTransport'));
const plugin = fs.readFileSync(base+'FrembedPlugin.kt','utf8');
assert.ok(plugin.includes('Copier les logs VIP'));
assert.ok(!plugin.includes('Diagnostics VIP'));
console.log('PASS: CS3D main popup bridge, same-site HTTPS allowlist, child popups denied, direct second WebView path, one-click log copy');

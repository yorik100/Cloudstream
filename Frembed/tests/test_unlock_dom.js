// Run from Frembed/: node tests/test_unlock_dom.js
// Fast standalone regression test of the JS selector embedded in Kotlin.
const fs = require('node:fs');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const root = 'src/main/kotlin/com/frembed/cloudstream/';
const selectorSource = fs.readFileSync(root+'FrembedVipUnlockControls.kt', 'utf8');
const webSource = fs.readFileSync(root+'FrembedVipWebView.kt', 'utf8');
const js = selectorSource.match(/val selectorJs: String = """([\s\S]*?)"""\.trimIndent\(\)/)?.[1];
assert.ok(js, 'Shared selector must be present');
assert.ok(webSource.match(/\$\{FrembedVipUnlockControls\.selectorJs\}/g)?.length === 2,
  'Main and secondary WebViews must share the same generic detector');
assert.ok(!js.includes('voir la pub et debloquer') && !js.includes('activer mon pass vip') &&
  !js.includes('voir une publicite') && !js.includes('debloquer'),
  'No per-theme button label is allowed in the generic selector');
assert.ok(!js.includes('0/3') && !js.includes('1/3') && !js.includes('2/3'),
  'No specific progress count is allowed');

function element(text='', {disabled=false, label=null, tag='BUTTON', parent=null}={}) {
  const attrs = new Map(label===null ? [] : [['aria-label',label]]);
  return {
    textContent:text, disabled, tagName:tag, parentElement:parent,
    getAttribute: name=>attrs.get(name)||null,
    hasAttribute: name=>attrs.has(name),
    getBoundingClientRect:()=>({width:200,height:45}),

  };
}
function test(label, {done=false,ambiguous=false,disabled=false,bar=true}={}) {
  const card = { textContent: 'Ton pass VIP gratuit ' + label,
    parentElement:null, getAttribute:()=>null,
    getBoundingClientRect:()=>({width:340,height:300}),
    contains(e){for(let p=e;p;p=p.parentElement)if(p===this)return true;return false;}}
  const progress = element('', {tag:'DIV',label:'7 sur 19',parent:card});
  const target = element(label,{parent:card,disabled});
  const other = ambiguous ? element('Autre action',{parent:card}) : null;
  const close = done ? element('Fermer cet onglet',{parent:card}) : null;
  const controls=[target,...(other?[other]:[]),...(close?[close]:[])];
  const document = {querySelectorAll(selector){
    if(selector.includes('[aria-label]'))return bar?[progress]:[];
    if(selector==='div')return [];
    if(selector.includes('dialog'))return [];
    return controls;
  }};
  const context={document,getComputedStyle:()=>({display:'block',visibility:'visible',opacity:'1'})};
  const r=vm.runInNewContext(js+'\nfrembedVipFindUnlock()',context);
  if(done){assert.equal(r.state,'done');assert.equal(r.element,close);}
  else if(ambiguous || disabled){assert.equal(r.state,'waiting');}
  else if(bar){assert.equal(r.state,'ready');assert.equal(r.element,target);}
  else{assert.equal(r.state,'waiting');}
}
for(const v of ['Voir la pub et débloquer · 0/3','Activer mon pass VIP · 2/3',
  'Voir une publicité · prêt','Débloquer · 0/3','Start your experience',
  'Texte complètement nouveau'])test(v);
test('Prêt',{done:true});
test('Débloquer',{ambiguous:true});
test('Débloquer',{disabled:true});
test('Débloquer',{bar:false});
console.log('PASS: shared generic DOM selector, old/mobile/new/future UI, completion, ambiguity, disabled and no-progress safety');

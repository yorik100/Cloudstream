// Run with: node tests/test_unlock_dom.js
// Evaluates the actual inline JavaScript injected in the VIP unlock WebView.
const fs = require('node:fs');
const assert = require('node:assert/strict');
const kotlin = fs.readFileSync('src/main/kotlin/com/frembed/cloudstream/FrembedVipWebView.kt', 'utf8');
const script = kotlin.match(/val script = """\s*([\s\S]*?)\s*"""\.trimIndent\(\)/);
assert.ok(script, 'The unlock scanner script must exist');
const js = script[1];
for(const fragment of [
  "t.includes('voir la pub et debloquer')",
  "t.includes('activer mon pass vip')",
  "t.includes('voir une publicite')"
]) {
  assert.ok(kotlin.includes(fragment), `${fragment} required`);
  assert.ok(js.includes(fragment), `${fragment} required in secondary WebView`);
}
assert.ok(!js.includes('progress:'), 'No numeric progress should be parsed');
assert.ok(!kotlin.includes('voir la publicite'), 'Only the three agreed labels should match');
assert.ok(!js.includes('.match(/'), 'No progress regex');
const mainLabels = kotlin.match(/const isPubLabel\s*=\s*t\s*=>\s*([\s\S]*?);/);
assert.ok(mainLabels, 'Main WebView label detection must exist');
for (const fragment of [
  "t.includes('voir la pub et debloquer')",
  "t.includes('activer mon pass vip')",
  "t.includes('voir une publicite')"
]) assert.ok(mainLabels[1].includes(fragment));
function execute(labels, allowClick = true) {
  const controls = labels.map(({text, disabled = false, size = 10}) => ({
    textContent: text,
    disabled,
    clicked: false,
    getBoundingClientRect() { return {width: size, height: size}; },
    click() { this.clicked = true; }
  }));
  global.document = {querySelectorAll() { return controls; }};
  global.getComputedStyle = () => ({display: 'block', visibility: 'visible'});
  const value = eval(js.replace('${allowClick}', String(allowClick)));
  return {result: JSON.parse(value), controls};
}
const variants = [
  'Voir la pub et débloquer',
  'Voir la pub et débloquer · 54/90',
  'Le bouton Voir la pub et débloquer maintenant',
  'Activer mon pass VIP',
  'Activer mon pass VIP · 17/21',
  'ACTIVER MON PASS VIP SANS COMPTEUR',
  'Voir une publicité',
  'Voir une publicité · prêt pour le film',
  'CLIQUEZ POUR VOIR UNE PUBLICITÉ ici'
];
for(const v of variants) {
  const {result,controls} = execute([{text: v}]);
  assert.equal(result.state, 'clicked', `${v} must be clicked`);
  assert.equal(controls[0].clicked, true);
  assert.equal('progress' in result, false, `${v} must not contain parsed progress`);
}
assert.equal(execute([{text:'Voir une publicité · test'}], false).result.state, 'ready');
for (const invalid of ['Regarder une pub', 'Voir la publicité', 'Autre bouton', 'Débloquer · 17/21']) {
  assert.equal(execute([{text:invalid}]).result.state, 'waiting', `${invalid} must be ignored`);
}
assert.equal(execute([{text:'Activer mon pass VIP',disabled:true}]).result.state, 'waiting');
assert.equal(execute([{text:'Activer mon pass VIP',size:1}]).result.state, 'waiting');
const finish=execute([{text:'Activer mon pass VIP'}, {text:'Fermer cet onglet'}]);
assert.equal(finish.result.state, 'done');
assert.ok(finish.controls.every(c=>!c.clicked), 'Do not click when completion is shown');
console.log(`PASS: ${variants.length} flexible labels, no hardcoded progress, main/secondary consistency, negatives, finish gate`);

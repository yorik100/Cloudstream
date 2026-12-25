// Run with "node --test Flemmix/tests/fiche.test.cjs". No packages or network.
// Execute the exact embedded JS against a minimal, isolated document model.
// Events supplied by the fixture model the two browser input paths. This does
// not exercise Android MotionEvent delivery or a real site's network behavior.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const dir = path.join(__dirname, '../src/main/kotlin/com/flemmix/cloudstream');
const source = name => fs.readFileSync(path.join(dir, name + '.kt'), 'utf8');
function script(file, name) {
  return source(file).split('val ' + name + ' = """')[1].split('"""')[0];
}
const tapSource = script('FlemmixFicheScripts', 'TAP');
const readerSource = script('FlemmixFicheScripts', 'READERS');
const positionSource = script('FlemmixKeepPlayerVisible', 'script');
const page = 'https://fiche.invalid/serie-1.html';
function fixture() {
  const box = {}, controls = {}, links = [], events = {}, clicks = [], frames = [];
  let pad = null, queries = 0, covered = false;
  const root = {
    contains:e => e === pad,
    appendChild(e){ pad = e; },
    scrollHeight: 1800, clientHeight: 720
  };
  const doc = {
    documentElement:root, readyState:'interactive', baseURI:page,
    body:{style:{}, scrollHeight:1800, getBoundingClientRect:()=>({height:1800})},
    addEventListener(name,fn){events[name]=fn;},
    createElement() {
      const handlers={};
      return {
        style:{}, setAttribute(){}, addEventListener(name,listener){handlers[name]=listener;},
        remove(){pad=null;},
        signal(type, trusted=true){ handlers[type]?.({target:this,isTrusted:trusted}); }
      };
    },
    elementFromPoint(){return covered ? null : pad;},
    querySelectorAll(selector){
      queries++;
      if (!selector.includes('a[data-v]')) return [];
      return links.filter(a => selector.split(',').some(part =>
        part.trim() === (a.group==='movie' ? '.tabs-sel' : 'div.'+a.group)+' a[data-v]'));
    },
    querySelector(selector){
      queries++;
      if (selector.startsWith('iframe#')) return frames[0] || null;
      const match = selector.match(/^\.clicbtn\[rel="(\w+)"\]$/);
      return match && controls[match[1]];
    }
  };
  const win = {innerWidth:1280, innerHeight:720, devicePixelRatio:1, scrollY:0};
  const ctx=vm.createContext({document:doc,window:win,innerHeight:720,innerWidth:1280,
    URL, location:new URL(page), getComputedStyle:e=>e.style});
  function call(src,args){
    const text='JSON.stringify(('+src+')(...'+JSON.stringify(args)+'))';
    return JSON.parse(vm.runInContext(text,ctx,{timeout:1000}));
  }
  function addGroup(group,ids,auto=true) {
    const node=box[group]={style:{display:'none'}};
    const control=controls[group]={
      selected:false,
      matches(){return this.selected;},
      click(){
        for(const [key,c] of Object.entries(controls)){
          c.selected = key===group;
          box[key].style.display = key===group ? 'block' : 'none';
        }
        if(auto) links.find(a=>a.group===group).click();
      }
    };
    ids.forEach(id=>{
      const a = {
        group, id, active:false, inline:null,
        closest(selector){
          if (selector==='a[data-v]') return this;
          return selector.split(',').some(x=>x.trim()==='div.'+group) ? node:null;
        },
        getAttribute(attr){return attr==='data-v'?id:this.inline;},
        classList:{contains:name=>name==='active-host' && a.active},
        click(){
          clicks.push(id);
          events.click?.({target:a});
          links.forEach(l=>l.active=l===a);
        }
      };
      links.push(a);
    });
    return control;
  }
  function frame(src,attr='src'){frames[0]={getAttribute:k=>k===attr?src:null};}
  const tap = (check=false)=>call(tapSource,[page,check]);
  function arm(){
    assert.equal(tap().state,'layout');
    assert.equal(tap().state,'ready');
  }
  function activate(){
    arm(); pad.signal('pointerdown'); pad.signal('click');
    assert.equal(tap(true).state,'confirmed');
    assert.equal(pad,null);
  }
  return {doc,win,ctx,arm,tap,activate,clicks,frame,links,addGroup,
    read:(...args)=>call(readerSource,args), position:()=>vm.runInContext(positionSource,ctx),
    cover:v=>covered=v,get pad(){return pad;}, get queries(){return queries;}};
}

test('about:blank, chargement et zone recouverte ne permettent aucun départ',()=>{
  const f=fixture();
  f.ctx.location=new URL('about:blank');
  assert.equal(f.tap().state,'navigation');
  f.ctx.location=new URL(page);
  f.doc.readyState='loading';
  assert.equal(f.tap().state,'loading');
  f.doc.readyState='interactive'; f.cover(true);
  assert.equal(f.tap().state,'covered');
  f.cover(false);
  assert.equal(f.tap().state,'layout');
  assert.equal(f.queries,0);
});
test('un envoi sans réception, un appui seul et un clic JS restent bloqués',()=>{
  const f=fixture();f.arm();
  assert.equal(f.tap(true).state,'sent');
  f.pad.signal('pointerdown',false);f.pad.signal('click',false);
  assert.equal(f.tap(true).state,'sent');
  f.pad.signal('touchstart');
  for(let i=0;i<5;i++){
    assert.equal(f.tap(true).state,'down');
    assert.equal(f.read('scan',1).state,'lost');
    assert.equal(f.position(),'locked');
  }
  assert.equal(f.queries,0); assert.deepEqual(f.clicks,[]);
  assert.equal(f.doc.body.style.zoom,undefined);
});
test('la confirmation exige le même document',()=>{
  const f=fixture(); f.arm();
  f.pad.signal('pointerdown'); f.pad.signal('click');
  f.doc.body={};
  assert.equal(f.tap(true).state,'lost');
});
test('la géométrie se stabilise avant envoi et tient compte de l’échelle',()=>{
  const f=fixture();
  f.win.visualViewport={offsetLeft:0,offsetTop:0,width:400,height:800,scale:1};
  f.win.devicePixelRatio=3;
  assert.equal(f.tap().state,'layout');
  f.win.visualViewport.width=360;
  assert.equal(f.tap().state,'layout');
  assert.deepEqual(f.tap(),{state:'ready',x:540,y:1200});
  f.pad.signal('touchstart'); f.pad.signal('click');
  assert.equal(f.tap(true).state,'confirmed');
  assert.equal(f.position(),'waiting');assert.ok(Number(f.doc.body.style.zoom)<1);
});
test('sélection VF et VOSTFR, première iframe tardive, un clic par lecteur',()=>{
  const f=fixture(); f.activate();
  f.addGroup('ep1vf',['fx1_a','fx1_b','fx1_c']);
  f.addGroup('ep1vostfr',['fx1_d','fx1_e','fx1_f']);
  f.addGroup('ep2vf',['fx1_wrong']);
  const rows=f.read('scan',1).groups;
  assert.deepEqual(rows.map(g=>g.lang),['vf','vs']);
  const resolved=[];
  for(const g of rows){
    assert.equal(f.read('select',1,g.lang).state,'selected');
    for(const [i,t] of g.tokens.entries()){
      assert.equal(f.read('start',1,g.lang,t).state,i===0?'automatic':'clicked');
      for(let j=0;j<3;j++)assert.equal(f.read('poll',1,g.lang,t).state,'waiting');
      const url='https://media.invalid/'+t;
      f.frame(url,i===1?'data-src':'src');
      assert.deepEqual(f.read('poll',1,g.lang,t),{state:'frame',url});
      resolved.push(t);
    }
  }
  assert.deepEqual(resolved,['fx1_a','fx1_b','fx1_c','fx1_d','fx1_e','fx1_f']);
  assert.deepEqual(f.clicks,resolved);
});
test('un épisode sans activation automatique ne récupère pas l’ancienne iframe',()=>{
  const f=fixture(); f.activate(); f.frame('https://media.invalid/old');
  f.addGroup('ep3vs',['fx1_new'],false);
  f.read('scan',3); f.read('select',3,'vs');
  assert.equal(f.read('start',3,'vs','fx1_new').state,'clicked');
  assert.equal(f.read('poll',3,'vs','fx1_new').state,'waiting');
  f.frame('https://media.invalid/new');
  assert.equal(f.read('poll',3,'vs','fx1_new').state,'frame');
  assert.deepEqual(f.clicks,['fx1_new']);
});
test('film, boutons chargés tardivement et gestionnaire conditionnel',()=>{
  const f=fixture(); f.activate();
  assert.equal(f.read('scan',0).state,'empty');
  f.addGroup('movie',['fx1_a','fx1_a','other']);
  assert.deepEqual(f.read('scan',0).groups,[{lang:'movie',tokens:['fx1_a']}]);
  f.links[0].inline='playSafe(this)';
  assert.equal(f.read('scan',0).state,'scripts');
  f.win.playSafe=()=>{};
  assert.equal(f.read('scan',0).state,'groups');
  f.links[0].active=true;
  f.frame('https://media.invalid/existing');
  f.read('select',0,'movie');
  assert.equal(f.read('start',0,'movie','fx1_a').state,'active');
  assert.deepEqual(f.clicks,[]);
});
test('le surlignage du nouveau lecteur ne valide jamais la vidéo précédente',()=>{
  const f=fixture();f.activate();
  f.addGroup('ep1vf',['fx1_a'],false);
  f.frame('https://media.invalid/previous');
  f.read('scan',1); f.read('select',1,'vf');
  f.links[0].active=true;
  assert.equal(f.read('start',1,'vf','fx1_a').state,'clicked');
  assert.equal(f.read('poll',1,'vf','fx1_a').state,'waiting');
  f.frame('https://media.invalid/correct');
  assert.equal(f.read('poll',1,'vf','fx1_a').url,'https://media.invalid/correct');
});
test('les premières coordonnées seules ne suffisent pas à confirmer le geste',()=>{
  const f=fixture();
  assert.equal(f.tap().state,'layout');
  f.pad.signal('pointerdown'); f.pad.signal('click');
  assert.equal(f.tap().state,'ready');
  assert.equal(f.tap(true).state,'sent');
  assert.equal(f.queries,0);
});
test('changement de chemin après réception du clic',()=>{
  const f=fixture(); f.activate();
  f.ctx.location=new URL('https://fiche.invalid/autre');
  assert.equal(f.read('scan',1).state,'lost'); assert.equal(f.position(),'locked');
  assert.equal(f.queries,0);
});
test('intégration Kotlin, un seul geste et aucun lecteur traité avant confirmation',()=>{
  const file=source('FlemmixFicheWebView');
  const provider=source('FlemmixProvider').split('override suspend fun loadLinks(')[1].split('private suspend fun findTmdbMatch')[0];
  assert.equal(file.match(/send\(MotionEvent\.ACTION_DOWN/g)?.length,1);
  assert.equal(file.match(/send\(MotionEvent\.ACTION_UP/g)?.length,1);
  assert.ok(file.indexOf('session.activate()') < file.indexOf('= onActivated()'));
  assert.ok(file.indexOf('= onActivated()') < file.indexOf('session.discover('));
  assert.ok(provider.includes('check(progress.confirmed)'));
  assert.ok(!/parseMovieServers\(|parseSeriesServers\(|queueNative\(player/.test(provider.split('onActivated = {')[0]));
  assert.doesNotMatch(source('FlemmixWebViewSettings')+file,/setOnHoverListener|dispatchHoverEvent|onCheckIsTextEditor|desktopBrowser/);
});

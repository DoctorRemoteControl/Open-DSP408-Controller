import {test,before,after} from 'node:test';
import assert from 'node:assert/strict';
import {mkdir,writeFile} from 'node:fs/promises';
import {chromium} from 'playwright-core';
import {fixture} from './fixture.mjs';
let browser;const profiles=[];
before(async()=>{browser=await chromium.launch({headless:true,...(process.env.DSP408_BROWSER_BIN?{executablePath:process.env.DSP408_BROWSER_BIN}:{}),args:['--no-sandbox']});});
after(async()=>{await browser?.close();if(process.env.DSP408_BROWSER_EVIDENCE_DIR){await mkdir(process.env.DSP408_BROWSER_EVIDENCE_DIR,{recursive:true});await writeFile(process.env.DSP408_BROWSER_EVIDENCE_DIR+'/network-profiles.json',JSON.stringify(profiles,null,2));}});
async function visit(run,{width=1366,height=1000,setup,ready=true}={}) {
 const api=await fixture();const context=await browser.newContext({viewport:{width,height},reducedMotion:'reduce',hasTouch:width<600,isMobile:width<600});const page=await context.newPage();
 if(setup)setup(api);
 const errors=[];page.on('pageerror',e=>errors.push(e.message));
 try {
  await page.goto(api.url+'/app/');if(ready)await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-slider')?.disabled===false);
  await run(page,api);assert.deepEqual(errors,[],'No uncaught JavaScript errors');
 } finally {await context.close();await api.close();}
}
async function until(predicate) {
 for(let attempt=0;attempt<200;attempt++){if(predicate())return;await new Promise(r=>setTimeout(r,10));}
 assert.fail('The fixture did not reach the expected HTTP processing point.');
}
const card=id=>`[data-channel="${id}"]`;
async function gain(page,id,value,event='change') {
 await page.locator(card(id)+' .gain-slider').evaluate((input,{value,event})=>{input.value=value;input.dispatchEvent(new Event(event,{bubbles:true}));},{value:String(value),event});
}
const waitOutcome=page=>page.waitForFunction(()=>{const n=document.querySelector('#notice');return !n.hidden&&/ACK|verified|acknowledged/i.test(n.textContent);});
async function strictVerification(page){await page.locator('.verification summary').click();await page.getByLabel('Read back after every change').check();}

test('desktop renders real API data, all channels and verified controls without startup POSTs',async()=>visit(async(page,api)=>{
 assert.equal(await page.locator('.channel-card').count(),12);assert.equal(api.posts().length,0);
 assert.equal(await page.locator('#usb-registration').isVisible(),false);
 assert.match(await page.locator('#firmware').textContent(),/FIR408 V0113P/);
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .meter-state').textContent==='Live level');
 assert.match(await page.locator(card('out8')+' .meter-number').textContent(),/−13.0 dB/);
 assert.ok(await page.locator(card('out1')+' .mute-toggle').isEnabled());
 assert.ok(await page.locator(card('out8')+' .mute-toggle').isEnabled());
 const requests=await page.evaluate(()=>performance.getEntriesByType('resource').map(r=>r.name));assert.ok(requests.every(url=>url.startsWith(api.url)));
 if(process.env.DSP408_BROWSER_EVIDENCE_DIR){await mkdir(process.env.DSP408_BROWSER_EVIDENCE_DIR,{recursive:true});await page.screenshot({path:process.env.DSP408_BROWSER_EVIDENCE_DIR+'/desktop.png',fullPage:true});}
}));

test('compact meters show only physical channels and restore controls on another device',async()=>visit(async(page,api)=>{
 await page.waitForFunction(()=>document.querySelector('[data-channel="out6"] .meter-state')?.textContent==='LIMIT');
 assert.equal(await page.locator(card('out1')+' .meter-state').textContent(),'CLIP unknown');
 assert.equal(await page.locator('.channel-card').count(),8);
 assert.equal(await page.locator(card('inc')+','+card('out7')).count(),0);
 assert.equal(await page.locator(card('out1')+' .gain-section').isVisible(),false);
 assert.equal(await page.locator('.verification').isVisible(),false);
 assert.equal(await page.locator('#refresh-button').isDisabled(),true);
 assert.match(await page.locator('#notice').textContent(),/read-only/);
 await page.selectOption('#device-select','second');
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-slider')?.disabled===false);
 assert.equal(await page.locator('.channel-card').count(),12);
 assert.equal(await page.locator(card('out8')+' .gain-section').isVisible(),true);
 assert.equal(api.posts().length,0);
},{ready:false,setup:api=>{
 const device=api.devices.main;
 device.firmware='DSP206 V0104P';device.cache='METER_ONLY';
 device.channels=device.channels.filter(channel=>channel.index<2||channel.index>=4&&channel.index<10);
 device.meterIndicators={
  out1:{clipActive:null,outputDynamics:{overviewIndicatorActive:false}},
  out6:{clipActive:false,outputDynamics:{overviewIndicatorActive:true}},
 };
}}));
test('compact LAN renders checked gain, mute and delay for its physical channels',async()=>visit(async(page,api)=>{
 await page.waitForFunction(()=>document.querySelector('[data-channel="out6"] .gain-slider')?.disabled===false);
 assert.equal(await page.locator('.channel-card').count(),8);
 assert.equal(await page.locator(card('out6')+' .phase-toggle').isVisible(),false);
 assert.ok(await page.locator(card('out6')+' .mute-toggle').isEnabled());
 assert.ok(await page.locator(card('out6')+' .delay-input').isEnabled());
 assert.equal(await page.locator('#refresh-button').isDisabled(),true);
 await gain(page,'out6',-3);
 await page.waitForFunction(()=>document.querySelector('[data-channel="out6"] .card-feedback')?.textContent.startsWith('Gain · read back'));
 assert.deepEqual(api.posts().map(post=>post.body),[{channelId:'out6',parameter:'gain',value:-3,verify:true}]);
 assert.match(await page.locator('#snapshot-status').textContent(),/Live controls/);
},{ready:false,setup:api=>{
 const device=api.devices.main;
 device.firmware='DSP206 V0104P';device.cache='METER_ONLY';device.compactScalars=true;
 device.channels=device.channels.filter(channel=>channel.index<2||channel.index>=4&&channel.index<10);
}}));

test('compact LAN edits input gates and output dynamics from confirmed settings',async()=>visit(async(page,api)=>{
 await page.waitForFunction(()=>document.querySelector('[data-channel="out6"]'));
 const editor=id=>page.locator(card(id)+' .dynamics-editor');
 const gate=editor('inb');
 assert.ok(await gate.isVisible());
 assert.equal(api.requests.filter(item=>item.path.endsWith('/channels/inb/gate')).length,0);
 await gate.getByText('Dynamics',{exact:true}).click();
 await gate.getByText('Stored bypass on',{exact:true}).waitFor();
 assert.equal(await gate.getByLabel('Hold (ms)').inputValue(),'100');
 await gate.getByLabel('Dynamics threshold (dB)').fill('-59.5');
 await gate.getByRole('button',{name:'Apply dynamics'}).click();
 await gate.getByText('Gate read back from DSP',{exact:true}).waitFor();

 const output=editor('out6');
 await output.getByText('Dynamics',{exact:true}).click();
 await output.getByText('Stored bypass on',{exact:true}).waitFor();
 await output.getByLabel('Compressor ratio').selectOption('1:2.0');
 await output.getByRole('button',{name:'Apply dynamics'}).click();
 await output.getByText('Compressor read back from DSP',{exact:true}).waitFor();
 await output.getByLabel('Processor',{exact:true}).selectOption('limiter');
 await output.getByText('Stored bypass on',{exact:true}).waitFor();
 assert.equal(await output.getByLabel('Compressor ratio').isVisible(),false);
 await output.getByLabel('Dynamics threshold (dB)').fill('-4.5');
 await output.getByLabel('Knee (dB)').fill('4');
 await output.getByRole('button',{name:'Apply dynamics'}).click();
 await output.getByText('Limiter read back from DSP',{exact:true}).waitFor();

 assert.deepEqual(api.posts().map(post=>[post.path,post.body]),[
  ['/api/v1/dsps/main/channels/inb/gate',{thresholdDb:-59.5,attackMs:1,releaseMs:100,holdMs:100}],
  ['/api/v1/dsps/main/channels/out6/compressor',{thresholdDb:-12.5,attackMs:10,releaseMs:200,kneeDb:3,ratio:'1:2.0'}],
  ['/api/v1/dsps/main/channels/out6/limiter',{thresholdDb:-4.5,attackMs:7,releaseMs:250,kneeDb:4}]
 ]);
 const linked=editor('ina');
 await linked.getByText('Dynamics',{exact:true}).click();
 await linked.getByText('Stored dynamics settings cannot be edited.',{exact:true}).waitFor();
 assert.ok(await linked.getByRole('button',{name:'Apply dynamics'}).isDisabled());
 await output.getByLabel('Knee (dB)').fill('5');
 api.devices.main.dynamics.out6.limiter.kneeDb=6;
 await output.getByRole('button',{name:'Apply dynamics'}).click();
 await output.getByText('Dynamics settings changed. Review the current values.',{exact:true}).waitFor();
 assert.equal(await output.getByLabel('Knee (dB)').inputValue(),'6');
 assert.equal(api.posts().length,3);
},{ready:false,setup:api=>{
 const device=api.devices.main;
 device.firmware='DSP206 V0104P';device.cache='METER_ONLY';
 device.channels=device.channels.filter(channel=>channel.index<2||channel.index>=4&&channel.index<10);
 device.channels.forEach(channel=>channel.compactDynamicsAvailable=true);
 const gate={thresholdDb:-90,attackMs:1,releaseMs:100,holdMs:100,compactWritable:true};
 device.dynamics={inb:{gate},ina:{gate:{...gate,compactWritable:false}},out6:{
  compressor:{ratioLabel:'1:1.0',thresholdDb:-12.5,attackMs:10,releaseMs:200,kneeDb:3,compactWritable:true},
  limiter:{thresholdDb:20,attackMs:7,releaseMs:250,kneeDb:0,compactWritable:true}
 }};
}}));

const compactToneSetup=api=>{
 const d=api.devices.main;
 d.firmware='DSP206 V0104P';d.cache='METER_ONLY';d.compactScalars=true;
 d.testTone={sourceRaw:1,sineSelectorRaw:1,sineFrequenciesHz:[20,25,31.5],writable:true};
};
test('compact LAN test tone reads on opening and applies source, sine and analog explicitly',async()=>visit(async(page,api)=>{
 const panel=page.locator('#test-tone');
 const toneRequests=()=>api.requests.filter(request=>request.path.startsWith('/api/')&&request.path.includes('/test-tone'));
 await panel.getByText('Test tone',{exact:true}).waitFor();
 assert.equal(toneRequests().length,0);
 await panel.getByText('Test tone',{exact:true}).click();
 const source=panel.getByLabel('Test tone source');
 const frequency=panel.getByLabel('Sine frequency');
 const apply=panel.getByRole('button',{name:'Apply test tone'});
 await source.waitFor();
 assert.equal(await source.inputValue(),'pinknoise');
 assert.equal(await frequency.inputValue(),'1');
 await source.selectOption('whitenoise');
 assert.equal(api.posts().length,0);
 await apply.click();
 await panel.getByText('Test tone read back from DSP.',{exact:true}).waitFor();
 assert.equal(await frequency.inputValue(),'1');
 await source.selectOption('sine');
 await frequency.selectOption('2');
 await apply.click();
 await panel.getByText('Test tone read back from DSP.',{exact:true}).waitFor();
 assert.equal(await source.inputValue(),'sine');
 assert.equal(await frequency.inputValue(),'2');
 await source.selectOption('analoginput');
 await apply.click();
 await panel.getByText('Test tone read back from DSP.',{exact:true}).waitFor();
 assert.equal(await source.inputValue(),'analoginput');
 assert.equal(await frequency.inputValue(),'2');
 assert.deepEqual(toneRequests().map(({method,path,body})=>[method,path.split('/main')[1],body]),[
  ['GET','/test-tone',undefined],['POST','/test-tone/source',{source:'whitenoise'}],['GET','/test-tone',undefined],
  ['POST','/test-tone/sine',{raw:2}],['GET','/test-tone',undefined],
  ['POST','/test-tone/off',{}],['GET','/test-tone',undefined]
 ]);
 await page.selectOption('#device-select','second');
 await panel.waitFor({state:'hidden'});
 assert.equal(api.posts().length,3);
},{ready:false,setup:compactToneSetup}));

test('test tone requires a fresh read after a failed write and is absent on USB',async()=>visit(async(page,api)=>{
 const panel=page.locator('#test-tone');
 await panel.getByText('Test tone',{exact:true}).click();
 const source=panel.getByLabel('Test tone source');
 const apply=panel.locator('#test-tone-apply');
 await source.waitFor();
 await source.selectOption('analoginput');
 await apply.click();
 await panel.getByText('Test tone readback failed',{exact:true}).waitFor();
 assert.ok(await apply.isDisabled());
 assert.equal(api.posts().length,1);
 api.devices.main.rejectTone=false;
 await panel.getByRole('button',{name:'Read test tone'}).click();
 await source.waitFor();
 assert.equal(await source.inputValue(),'pinknoise');
 await page.selectOption('#device-select','second');
 await page.waitForFunction(()=>document.querySelector('#firmware')?.textContent==='DSP204 V0104');
 assert.ok(await panel.isHidden());
 assert.equal(api.requests.filter(request=>request.path.includes('/second/test-tone')).length,0);
},{ready:false,setup:api=>{
 compactToneSetup(api);
 api.devices.main.rejectTone=true;
 Object.assign(api.devices.second,{firmware:'DSP204 V0104',cache:'METER_ONLY',transport:'usb',usbDevice:'/dev/hidraw4'});
}}));

test('unknown stored sine selector allows analog recovery and an explicit sine selection',async()=>visit(async(page,api)=>{
 const panel=page.locator('#test-tone');
 await panel.getByText('Test tone',{exact:true}).click();
 await panel.getByText('Unknown source (raw 259) · Unknown sine selector (raw 285)',{exact:true}).waitFor();
 const source=panel.getByLabel('Test tone source');
 const frequency=panel.getByLabel('Sine frequency');
 const apply=panel.getByRole('button',{name:'Apply test tone'});
 await source.selectOption('pinknoise');
 assert.ok(await apply.isDisabled());
 await source.selectOption('sine');
 assert.ok(await apply.isDisabled());
 await frequency.selectOption('0');
 assert.ok(await apply.isEnabled());
 await source.selectOption('analoginput');
 assert.ok(await apply.isEnabled());
 assert.equal(api.posts().length,0);
 await apply.click();
 await panel.getByText('Analog input · 20 Hz stored',{exact:true}).waitFor();
 assert.deepEqual(api.posts().map(request=>request.path),['/api/v1/dsps/main/test-tone/off']);
},{ready:false,setup:api=>{
 compactToneSetup(api);
 Object.assign(api.devices.main.testTone,{sourceRaw:259,sineSelectorRaw:285});
}}));

for (const transport of ['tcp','usb']) {
 test(`DSP408 V0104P test tone is read-only on ${transport}`,async()=>visit(async(page,api)=>{
  const panel=page.locator('#test-tone');
  await panel.getByText('Test tone',{exact:true}).click({timeout:5000});
  await panel.getByText('Sine · 1000 Hz stored',{exact:true}).waitFor();
  assert.ok(await panel.locator('#test-tone-apply').isHidden());
  await panel.locator('form').evaluate(form=>form.dispatchEvent(new Event('submit',{cancelable:true})));
  await panel.getByRole('button',{name:'Read test tone'}).click();
  await until(()=>api.requests.filter(request=>request.path.endsWith('/main/test-tone')).length===2);
  assert.equal(api.posts().length,0);
 },{ready:false,setup:api=>{
  Object.assign(api.devices.main,{firmware:'DSP408 V0104P',transport,usbDevice:'/dev/hidraw4',cache:'METER_ONLY',
   testTone:{sourceRaw:3,sineSelectorRaw:1,sineFrequenciesHz:[20,1000],writable:false}});
 }}));
}

for (const transport of ['tcp','usb']) {
 test(`DSP408 V0104 test tone honors ${transport} write capability`,async()=>visit(async(page,api)=>{
  const panel=page.locator('#test-tone');
  await panel.getByText('Test tone',{exact:true}).click({timeout:5000});
  await panel.getByText('Sine · 1000 Hz stored',{exact:true}).waitFor();
  if(transport==='usb'){
   assert.ok(await panel.locator('#test-tone-apply').isHidden());
   assert.equal(api.posts().length,0);
  } else {
   await panel.getByLabel('Test tone source').selectOption('analoginput');
   await panel.getByRole('button',{name:'Apply test tone'}).click();
   await panel.getByText('Analog input · 1000 Hz stored',{exact:true}).waitFor();
   assert.deepEqual(api.posts().map(entry=>entry.path),['/api/v1/dsps/main/test-tone/off']);
  }
 },{ready:false,setup:api=>{
  Object.assign(api.devices.main,{firmware:'DSP408 V0104',transport,usbDevice:'/dev/hidraw4',
   testTone:{sourceRaw:3,sineSelectorRaw:1,sineFrequenciesHz:[20,1000],writable:transport==='tcp'}});
 }}));
}

for(const transport of ['tcp','usb']) {
 test(`DSP408 V0104 reads crossover on demand over ${transport}`,async()=>visit(async(page,api)=>{
   const panel=page.locator(card('out2')+' .crossover-readback');
   const requests=()=>api.requests.filter(request=>request.path.endsWith('/channels/out2/crossover'));
   await panel.waitFor();
   assert.equal(requests().length,0);
   await panel.locator('summary').click();
   await panel.getByText('1000.0 Hz · BW -18',{exact:true}).waitFor();
   await panel.getByText('2000.0 Hz · Bypass',{exact:true}).waitFor();
   assert.equal(requests().length,1);
   api.devices.main.rejectCrossover=true;
   await panel.getByRole('button',{name:'Read crossover'}).click();
   await panel.getByText('Crossover readback failed',{exact:true}).waitFor();
   assert.equal(await panel.locator('.crossover-hp').textContent(),'Unknown');
   assert.equal(await panel.locator('.crossover-lp').textContent(),'Unknown');
   assert.deepEqual(requests().map(request=>request.method),['GET','GET']);
   assert.equal(api.posts().length,0);
  },{ready:false,setup:api=>{
   const device=api.devices.main;
   device.firmware='DSP408 V0104';device.transport=transport;
   device.crossovers={out2:{
    highPass:{frequencyHz:1000,slope:'BW -18',bypass:false},
    lowPass:{frequencyHz:2000,slope:null,bypass:true},lanWriteSupported:false
   }};
  }}));
}

for(const firmware of ['DSP408 V0104','DSP408 V0104P','FIR408 V0113P','FIR408 V0115P']){
 test(`${firmware} displays observed link groups and clears them when a fresh read fails`,async()=>visit(async(page,api)=>{
  const panel=page.locator('#channel-links');
  const requests=()=>api.requests.filter(request=>request.path.endsWith('/links'));
  await panel.waitFor({timeout:4000});
  assert.equal(requests().length,0);
  await panel.getByText('Channel links',{exact:true}).click();
  const table=panel.getByRole('table');
  await table.waitFor();
  assert.deepEqual(await table.getByRole('row').filter({hasText:'Out8'}).last().getByRole('cell').allTextContents(),
   ['Out8','Out2','Out2, Out8']);
  await table.getByText('Independent',{exact:true}).waitFor();
  await table.getByText('Unknown',{exact:true}).waitFor();
  api.devices.main.rejectLinks=true;
  await panel.getByRole('button',{name:'Read link groups'}).click();
  await panel.getByText('Link groups could not be read',{exact:true}).waitFor();
  assert.equal(await table.isVisible(),false);
  assert.deepEqual(requests().map(request=>request.method),['GET','GET']);
  assert.equal(api.posts().length,0);
 },{ready:false,setup:api=>{
  const device=api.devices.main;
  device.firmware=firmware;
  device.links=[
   {channelId:'ina',ownerId:null,memberIds:[],storedMask:0},
   {channelId:'out1',ownerId:'out1',memberIds:['out1'],storedMask:1},
   {channelId:'out2',ownerId:'out2',memberIds:['out2','out8'],storedMask:130},
   {channelId:'out8',ownerId:'out2',memberIds:['out2','out8'],storedMask:0},
  ];
 }}));
}

const linkPosts=api=>api.posts().filter(r=>r.path.includes('/links/'));
const openLinks=async page=>{
 const panel=page.locator('#channel-links');
 await panel.locator('summary').click();
 await panel.getByRole('table').waitFor();
 return panel;
};

test('opening channel links during a refresh reads the rows once the processor is ready',async()=>visit(async(page,api)=>{
 const {promise:gate,resolve:release}=Promise.withResolvers();
 await page.route('**/main/refresh',async route=>{await gate;await route.continue();});
 const refresh=page.waitForRequest(request=>request.url().endsWith('/main/refresh'));
 await page.getByRole('button',{name:'Refresh',exact:true}).click();
 await refresh;
 const panel=page.locator('#channel-links');
 try {
  await panel.locator('summary').click();
  assert.ok(await panel.locator('.link-read').isDisabled());
 } finally {release();}
 await panel.getByRole('table').waitFor({timeout:3000});
 assert.equal(api.requests.filter(r=>r.path.endsWith('/links')).length,1);
},{setup:api=>classicOutputs(api)}));

test('link editing reviews the owner and FIR copy before submitting the original plan',async()=>visit(async(page,api)=>{
 const panel=await openLinks(page);
 assert.ok(await page.locator(card('out8')+' .gain-slider').isDisabled());
 assert.match(await page.locator('#notice').textContent(),/Channel link editing is available/);
 const direction=panel.getByLabel('Channel bank');
 await direction.waitFor({timeout:2000});
 await direction.selectOption('out');
 assert.equal(await panel.getByRole('checkbox',{name:'InA',exact:true}).count(),0);
 await panel.getByRole('checkbox',{name:'Out7',exact:true}).check();
 await panel.getByRole('checkbox',{name:'Out2',exact:true}).check();
 await panel.getByRole('button',{name:'Review link change'}).click();
 await panel.getByText('Out2 will lead the group Out2, Out7.',{exact:true}).waitFor();
 await panel.getByText(/FIR coefficients/).waitFor();
 assert.deepEqual(linkPosts(api).map(r=>r.body),[{operation:'create',channels:['out2','out7']}]);
 assert.equal(await page.evaluate(()=>Object.keys(localStorage).some(key=>key.startsWith('dsp408.link-plan.'))),false);
 await page.locator('#language').selectOption('de');
 await panel.getByText(/gespeicherten FIR-Koeffizienten/).waitFor();
 await panel.getByRole('button',{name:'Änderung anwenden'}).waitFor();
 await page.locator('#language').selectOption('en');
 await panel.getByRole('button',{name:'Apply link change'}).click();
 await panel.getByText('Link groups verified on the DSP.',{exact:true}).waitFor();
 assert.equal(linkPosts(api)[1].path,'/api/v1/dsps/main/links/apply');
 assert.deepEqual(linkPosts(api)[1].body,api.devices.main.linkPlan);
 assert.deepEqual(await panel.getByRole('row').filter({hasText:/^Out7/}).getByRole('cell').allTextContents(),
  ['Out7','Out2','Out2, Out7']);
 assert.equal(await page.evaluate(()=>Object.keys(localStorage).some(key=>key.startsWith('dsp408.link-plan.'))),false);
},{ready:false,setup:api=>classicOutputs(api,'FIR408 V0115P')}));

test('creating a link group invalidates the copied crossover readbacks',async()=>visit(async(page,api)=>{
 const crossover=page.locator(card('out8')+' .crossover-readback');
 await crossover.locator('summary').click();
 await crossover.getByText('100.0 Hz · LR -24',{exact:true}).waitFor();
 const panel=await openLinks(page);
 await panel.getByLabel('Channel bank').selectOption('out');
 await panel.getByRole('checkbox',{name:'Out2',exact:true}).check();
 await panel.getByRole('checkbox',{name:'Out8',exact:true}).check();
 await panel.getByRole('button',{name:'Review link change'}).click();
 const apply=panel.getByRole('button',{name:'Apply link change'});
 await apply.waitFor();
 api.devices.main.crossovers.out8.highPass.frequencyHz=250;
 await apply.click();
 await panel.getByText('Link groups verified on the DSP.',{exact:true}).waitFor();
 assert.equal(await crossover.evaluate(node=>node.open),false);
 await crossover.locator('summary').click();
 await crossover.getByText('250.0 Hz · LR -24',{exact:true}).waitFor();
},{setup:api=>classicOutputs(api)}));

test('link editing dissolves a group via its follower and explains the copied settings stay',async()=>visit(async(page,api)=>{
 const panel=await openLinks(page);
 const operation=panel.getByLabel('Link operation');
 await operation.waitFor({timeout:2000});
 await operation.selectOption('dissolve');
 await panel.getByLabel('Group member').selectOption('out8');
 await panel.getByRole('button',{name:'Review link change'}).click();
 await panel.getByText('Dissolve the group Out2, Out8?',{exact:true}).waitFor();
 await panel.getByText(/Each channel keeps its current settings/).waitFor();
 assert.deepEqual(linkPosts(api).map(r=>r.body),[{operation:'dissolve',channels:['out8']}]);
 await panel.getByRole('button',{name:'Apply link change'}).click();
 await panel.getByText('Link groups verified on the DSP.',{exact:true}).waitFor();
 assert.deepEqual(linkPosts(api)[1].body,api.devices.main.linkPlan);
 assert.deepEqual(await panel.getByRole('row').filter({hasText:/^Out8/}).getByRole('cell').allTextContents(),
  ['Out8','Out8','Independent']);
},{setup:api=>{
 classicOutputs(api);
 for(const row of api.devices.main.links.filter(c=>['out2','out8'].includes(c.channelId))) {
  Object.assign(row,{ownerId:'out2',memberIds:['out2','out8'],storedMask:row.channelId==='out2'?130:0});
 }
}}));

test('a lost link reply survives reload and device changes and resumes only after a fresh read and click',async()=>visit(async(page,api)=>{
 let panel=await openLinks(page);
 const first=panel.getByRole('checkbox',{name:'InA',exact:true});
 await first.waitFor({timeout:2000});
 await first.check();
 await panel.getByRole('checkbox',{name:'InD',exact:true}).check();
 await panel.getByRole('button',{name:'Review link change'}).click();
 api.devices.main.loseLinkReply='after-headers';
 await panel.getByRole('button',{name:'Apply link change'}).click();
 await panel.getByText('Link change could not be verified. The plan is saved.',{exact:true}).waitFor();
 assert.deepEqual(await page.evaluate(()=>JSON.parse(Object.entries(localStorage).find(([key])=>key.startsWith('dsp408.link-plan.'))[1])),
  api.devices.main.linkPlan);
 await page.reload();
 await page.locator('#channel-links summary').getByText('Saved change',{exact:true}).waitFor();
 panel=await openLinks(page);
 await panel.getByRole('button',{name:'Resume saved link change'}).waitFor();
 assert.equal(linkPosts(api).length,2);
 await page.getByRole('button',{name:'Disconnect',exact:true}).click();
 const offline=page.getByText('A link change is saved for this address. Reconnect the processor to check its progress.',{exact:true});
 await offline.waitFor({timeout:2000});
 await page.reload();
 await offline.waitFor({timeout:2000});
 assert.ok(await panel.isHidden());
 await page.locator('#device-select').selectOption('second');
 await offline.waitFor({state:'hidden'});
 await page.locator('#device-select').selectOption('main');
 await offline.waitFor();
 assert.equal(linkPosts(api).length,2);
 await page.getByRole('button',{name:'Connect',exact:true}).click();
 panel=await openLinks(page);
 await panel.getByRole('button',{name:'Resume saved link change'}).waitFor();
 assert.equal(linkPosts(api).length,2);
 await page.locator('#device-select').selectOption('second');
 await page.waitForFunction(()=>document.querySelector('#footer-status').textContent.startsWith('second ·'));
 panel=await openLinks(page);
 assert.equal(await panel.getByRole('button',{name:'Resume saved link change'}).isVisible(),false);
 assert.equal(linkPosts(api).length,2);
 await page.locator('#device-select').selectOption('main');
 await page.waitForFunction(()=>document.querySelector('#firmware').textContent==='DSP408 V0104');
 panel=await openLinks(page);
 const start=api.requests.length;
 await panel.getByRole('button',{name:'Resume saved link change'}).click();
 await panel.getByText('Link groups verified on the DSP.',{exact:true}).waitFor();
 assert.deepEqual(api.requests.slice(start).filter(r=>r.path.includes('/links')).map(r=>[r.method,r.path]),[
  ['GET','/api/v1/dsps/main/links'],['POST','/api/v1/dsps/main/links/apply']
 ]);
 assert.deepEqual(linkPosts(api)[2].body,linkPosts(api)[1].body);
 assert.notEqual(linkPosts(api)[2].requestKey,linkPosts(api)[1].requestKey);
 assert.equal(await panel.locator('.link-pending').isVisible(),false);
 assert.equal(api.linkAttempts.length,2);
},{setup:api=>{
 classicOutputs(api);
 api.devices.second.firmware='DSP408 V0104';
 api.devices.second.links=structuredClone(api.devices.main.links);
}}));

test('link transport replay carries the same attempt key and cannot advance a prefix',async()=>visit(async(page,api)=>{
 const panel=await openLinks(page);
 await panel.getByRole('checkbox',{name:'InA',exact:true}).check({timeout:2000});
 await panel.getByRole('checkbox',{name:'InD',exact:true}).check();
 await panel.getByRole('button',{name:'Review link change'}).click();
 api.devices.main.loseLinkReply='before-headers';
 await panel.getByRole('button',{name:'Apply link change'}).click();
 await panel.getByText('Link change could not be verified. The plan is saved.',{exact:true}).waitFor({timeout:5000});
 const deliveries=linkPosts(api).filter(r=>r.path.endsWith('/apply'));
 assert.ok(deliveries.length>=1);
 assert.match(deliveries[0].requestKey,/^[0-9a-f]{32}$/);
 assert.ok(deliveries.every(r=>r.requestKey===deliveries[0].requestKey));
 assert.equal(api.linkAttempts.length,1);
 assert.equal(api.devices.main.links.find(c=>c.channelId==='ind').ownerId,'ind');
},{setup:api=>classicOutputs(api)}));

test('link editing refuses to apply when the browser cannot save the reviewed plan',async()=>visit(async(page,api)=>{
 const panel=await openLinks(page);
 await panel.getByRole('checkbox',{name:'InA',exact:true}).check({timeout:2000});
 await panel.getByRole('checkbox',{name:'InB',exact:true}).check();
 await panel.getByRole('button',{name:'Review link change'}).click();
 await page.evaluate(()=>{
  const write=Storage.prototype.setItem;
  Storage.prototype.setItem=function(key,value){
   if(key.startsWith('dsp408.link-plan.'))throw new Error('Browser storage denied');
   return write.call(this,key,value);
  };
 });
 await panel.getByRole('button',{name:'Apply link change'}).click();
 await panel.getByText(/Browser storage for the link plan is unavailable/).waitFor({timeout:5000});
 assert.deepEqual(linkPosts(api).map(r=>r.path),['/api/v1/dsps/main/links/plan']);
},{setup:api=>classicOutputs(api)}));

test('a late link review is discarded when a different DSP is selected',async()=>visit(async(page,api)=>{
 const panel=await openLinks(page);
 const first=panel.getByRole('checkbox',{name:'InA',exact:true});
 await first.waitFor({timeout:2000});
 await first.check();
 await panel.getByRole('checkbox',{name:'InB',exact:true}).check();
 await panel.getByRole('button',{name:'Review link change'}).click();
 await until(()=>linkPosts(api).length===1);
 await page.locator('#device-select').selectOption('second');
 await page.waitForFunction(()=>document.querySelector('#firmware').textContent==='FIR408 V0115P');
 await openLinks(page);
 await page.waitForResponse(r=>r.url().endsWith('/main/links/plan'));
 assert.equal(await panel.getByRole('button',{name:'Apply link change'}).isVisible(),false);
 assert.deepEqual(linkPosts(api).map(r=>r.path),['/api/v1/dsps/main/links/plan']);
},{setup:api=>{
 classicOutputs(api);
 api.devices.main.linkPlanDelayMs=800;
 api.devices.second.firmware='FIR408 V0115P';
 api.devices.second.links=structuredClone(api.devices.main.links);
}}));

for(const firmware of ['4x4MINI V010','4x4MINIPRO V010']){
 test(`${firmware} USB offers link review on its eight channels and can resume the intent after reconnect`,async()=>visit(async(page,api)=>{
  let panel=await openLinks(page);
  assert.equal(await panel.getByRole('row').count(),9);
  assert.ok(await page.locator(card('out4')+' .gain-slider').isDisabled());
  await panel.getByLabel('Channel bank').selectOption('out');
  assert.equal(await panel.getByRole('checkbox').count(),4);
  await panel.getByRole('checkbox',{name:'Out1',exact:true}).check();
  await panel.getByRole('checkbox',{name:'Out4',exact:true}).check();
  await panel.getByRole('button',{name:'Review link change'}).click();
  await panel.getByText('Out1 will lead the group Out1, Out4.',{exact:true}).waitFor();
  await panel.getByText(/Each channel keeps its name. Outputs keep their routing./).waitFor();
  api.devices.main.loseLinkReply='after-apply';
  await panel.getByRole('button',{name:'Apply link change'}).click();
  await panel.getByText('Link change could not be verified. The plan is saved.',{exact:true}).waitFor();
  await page.getByRole('button',{name:'Disconnect',exact:true}).click();
  await page.getByText('A link change is saved for this address. Reconnect the processor to check its progress.',{exact:true}).waitFor();
  assert.equal(linkPosts(api).length,2);
  api.devices.main.usbDevice='/dev/hidraw5';
  await page.getByRole('button',{name:'Connect',exact:true}).click();
  panel=await openLinks(page);
  assert.equal(linkPosts(api).length,2);
  await panel.getByRole('button',{name:'Resume saved link change'}).click();
  await panel.getByText('Link groups verified on the DSP.',{exact:true}).waitFor();
  assert.deepEqual(linkPosts(api)[2].body,linkPosts(api)[1].body);
  assert.equal(await panel.getByRole('row').count(),9);
 },{ready:false,setup:api=>{
  const device=api.devices.main;
  device.firmware=firmware;
  device.transport='usb';
  device.usbDevice='/dev/hidraw4';
  device.cache='READ_ONLY';
  device.miniLinkWrites=true;
  device.channels=device.channels.slice(0,8);
  device.links=device.channels.map(channel=>({channelId:channel.id,ownerId:channel.id,memberIds:[channel.id],
   storedMask:1<<(channel.index%4)}));
 }}));
}

for(const [firmware,transport] of [['DSP408 V0104','usb'],['FIR408 V0115P','usb'],['DSP204 V0104P','usb'],['FIR408 V0113P','tcp']]){
 test(firmware+' '+transport+' shows read-only link groups',async()=>visit(async(page,api)=>{
  const panel=await openLinks(page);
  await panel.getByText('Link groups are read-only for this processor.',{exact:true}).waitFor({timeout:2000});
  assert.equal(await panel.getByLabel('Link operation').isVisible(),false);
  assert.equal(await panel.getByRole('button',{name:'Resume saved link change'}).isVisible(),false);
  assert.equal(linkPosts(api).length,0);
 },{ready:false,setup:api=>{
  classicOutputs(api,firmware);
  api.devices.main.transport=transport;
  api.devices.main.usbDevice='/dev/hidraw4';
 }}));
}

for(const [firmware,last,count] of [['DSP204 V0104','Out4',6],['DSP206 V0104P','Out6',8],['DSP408 V0104P','Out8',12]]) {
 test(firmware+' can create a group on the last physical output',async()=>visit(async(page,api)=>{
  const panel=await openLinks(page);
  await panel.getByLabel('Channel bank').selectOption('out');
  await panel.getByRole('checkbox',{name:'Out2',exact:true}).check();
  await panel.getByRole('checkbox',{name:last,exact:true}).check();
  await panel.getByRole('button',{name:'Review link change'}).click();
  await panel.getByRole('button',{name:'Apply link change'}).click();
  await panel.getByText('Link groups verified on the DSP.',{exact:true}).waitFor();
  assert.equal(linkPosts(api)[1].body.beforeMasks.length,count);
  assert.deepEqual(linkPosts(api)[1].body.memberIds,['out2',last.toLowerCase()]);
 },{ready:false,setup:api=>classicOutputs(api,firmware)}));
}

test('DSP408 V0104P shows read-only crossover and dynamics settings',async()=>visit(async(page,api)=>{
 const crossover=page.locator(card('out2')+' .crossover-readback');
 await crossover.getByText('Crossover (read-only)',{exact:true}).click();
 await crossover.getByText('1000.0 Hz · BW -18',{exact:true}).waitFor();
 await crossover.getByText('2000.0 Hz · Bypass',{exact:true}).waitFor();
 const dynamics=page.locator(card('out8')+' .dynamics-editor');
 await dynamics.getByText('Dynamics',{exact:true}).click();
 await dynamics.getByText('Stored dynamics settings cannot be edited.',{exact:true}).waitFor();
 assert.equal(await dynamics.getByLabel('Dynamics threshold (dB)').inputValue(),'-6.5');
 assert.ok(await dynamics.getByRole('button',{name:'Apply dynamics'}).isDisabled());
 await dynamics.getByLabel('Processor',{exact:true}).selectOption('limiter');
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .dynamics-form [name="thresholdDb"]').value==='3.5');
 assert.ok(await dynamics.getByRole('button',{name:'Apply dynamics'}).isDisabled());
 assert.equal(api.posts().length,0);
},{ready:false,setup:api=>{
 const device=api.devices.main;
 device.firmware='DSP408 V0104P';device.cache='METER_ONLY';
 device.channels.forEach(channel=>channel.compactDynamicsAvailable=true);
 device.crossovers={out2:{
  highPass:{frequencyHz:1000,slope:'BW -18',bypass:false},
  lowPass:{frequencyHz:2000,slope:null,bypass:true},lanWriteSupported:false
 }};
 device.dynamics={out8:{
  compressor:{ratioLabel:'1:3.5',thresholdDb:-6.5,attackMs:15,releaseMs:207,kneeDb:10,compactWritable:false},
  limiter:{thresholdDb:3.5,attackMs:17,releaseMs:307,kneeDb:11,compactWritable:false}
 }};
}}));

test('compact LAN matrix sends exact assignments and checked mix gains for physical outputs',async()=>visit(async(page,api)=>{
 await page.waitForFunction(()=>document.querySelector('[data-channel="out6"]'));
 const editor=page.locator(card('out6')+' .matrix-editor');
 assert.equal(await editor.isVisible(),true);
 assert.equal(await page.locator(card('ina')+' .matrix-editor').isVisible(),false);
 assert.equal(api.requests.filter(item=>item.path.endsWith('/matrix/out6')).length,0);
 await editor.getByText('Routing matrix',{exact:true}).click();
 await editor.getByLabel('InA',{exact:true}).waitFor();
 assert.ok(await editor.getByLabel('InA',{exact:true}).isChecked());
 await editor.getByLabel('InB',{exact:true}).check();
 await editor.getByRole('button',{name:'Apply routes'}).click();
 await editor.getByText('Routes read back from DSP',{exact:true}).waitFor();
 await editor.getByLabel('Mix input').selectOption('inb');
 await editor.getByLabel('Mix gain (dB)').fill('-6.29');
 await editor.getByRole('button',{name:'Apply mix gain'}).click();
 await editor.getByText('Mix gain read back from DSP',{exact:true}).waitFor();
 assert.equal(await editor.getByLabel('Mix gain (dB)').inputValue(),'-6.2');
 assert.deepEqual(api.posts().map(post=>[post.path,post.body]),[
  ['/api/v1/dsps/main/matrix/route',{output:'out6',inputs:['ina','inb']}],
  ['/api/v1/dsps/main/matrix/crosspoint-gain',{output:'out6',input:'inb',db:-6.29}]
 ]);
 await editor.getByLabel('InA',{exact:true}).uncheck();
 api.devices.main.matrix.out6.routeMask=2;
 api.devices.main.matrix.out6.routedInputIds=['inb'];
 await editor.getByRole('button',{name:'Apply routes'}).click();
 await editor.getByText('Routing settings changed. Review the current values.',{exact:true}).waitFor();
 assert.equal(api.posts().length,2);
 const invalid=page.locator(card('out1')+' .matrix-editor');
 await invalid.getByText('Routing matrix',{exact:true}).click();
 await invalid.getByText('Stored routing settings cannot be edited.',{exact:true}).waitFor();
 assert.ok(await invalid.getByRole('button',{name:'Apply routes'}).isDisabled());
},{ready:false,setup:api=>{
 const device=api.devices.main;
 device.firmware='DSP206 V0104P';device.cache='METER_ONLY';
 device.channels=device.channels.filter(channel=>channel.index<2||channel.index>=4&&channel.index<10);
 device.channels.forEach(channel=>channel.compactMatrixAvailable=channel.index>=4);
 const crosspoints=[{inputId:'ina',gainDb:-1,gainConfirmedFromDevice:true},
  {inputId:'inb',gainDb:-10.9,gainConfirmedFromDevice:true}];
 device.matrix={out6:{routedInputIds:['ina'],routeMask:1,compactWritable:true,crosspoints},
  out1:{routedInputIds:['ina'],routeMask:0x8001,compactWritable:false,crosspoints:structuredClone(crosspoints)}};
}}));

test('compact PEQ reads on request and applies one checked band with distinct global bypass',async()=>visit(async(page,api)=>{
 const editor=page.locator(card('out6')+' .peq-editor');
 await editor.getByText('Parametric EQ',{exact:true}).click();
 await editor.getByText('Channel-wide bypass on',{exact:true}).waitFor();
 assert.equal(api.posts().length,0);
 await editor.getByLabel('Band',{exact:true}).selectOption('9');
 await editor.getByLabel('PEQ gain (dB)').fill('3.19');
 await editor.getByLabel('Band bypass').check();
 await editor.getByRole('button',{name:'Apply PEQ band'}).click();
 await editor.getByText('Band read back from DSP',{exact:true}).waitFor();
 assert.deepEqual(api.posts().map(post=>[post.path,post.body]),[
  ['/api/v1/dsps/main/channels/out6/peq/9',{type:'Peak',hz:1000,q:1,gainDb:3.19,bypass:true}]
 ]);
 assert.equal(await editor.getByLabel('PEQ gain (dB)').inputValue(),'3.1');
 const linked=page.locator(card('ina')+' .peq-editor');
 await linked.getByText('Parametric EQ',{exact:true}).click();
 await linked.getByText('Linked channel · band edits unavailable',{exact:true}).waitFor();
 assert.ok(await linked.getByRole('button',{name:'Apply PEQ band'}).isDisabled());
},{ready:false,setup:api=>{
 const device=api.devices.main;
 device.firmware='DSP206 V0104P';device.cache='METER_ONLY';
 device.channels=device.channels.filter(channel=>channel.index<2||channel.index>=4&&channel.index<10);
 device.channels.forEach(channel=>channel.compactPeqAvailable=true);
 device.peq={ina:{input:true,compactBandWritable:false,globalBypass:false,bands:[
  {bandIndex:1,frequencyHz:1000,q:1,gainDb:0,filterType:'Peak',bypass:false}
 ]},out6:{input:false,compactBandWritable:true,globalBypass:true,bands:[1,9].map(bandIndex=>(
  {bandIndex,frequencyHz:1000,q:1,gainDb:0,filterType:'Peak',bypass:false}
 ))}};
}}));

test('managed USB registration selects the offline device and waits for an explicit Connect',async()=>visit(async(page,api)=>{
 const selector='hid:'+'a12b'.repeat(16);
 await page.getByText('Add USB device',{exact:true}).click();
 await page.getByLabel('Device ID').fill('Rack-Usb');
 await page.getByLabel('USB selector').fill(selector);
 await page.getByRole('button',{name:'Register USB device'}).click();
 await page.waitForFunction(id=>document.querySelector('#device-select').value===id,'rack-usb');
 assert.match(await page.locator('#device-address').textContent(),new RegExp(selector));
 assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true);
 assert.deepEqual(api.posts().map(p=>[p.path,p.body]),[
  ['/api/v1/devices',{id:'Rack-Usb',transport:'usb',usbDevice:selector,autoConnect:false}]
 ]);
 const connect=page.getByRole('button',{name:'Connect',exact:true});
 await connect.click();
 await page.waitForFunction(()=>document.querySelector('#device-status').textContent==='Connected');
 assert.equal(api.posts().at(-1).path,'/api/v1/dsps/rack-usb/connection/connect');
},{width:360,height:800,ready:false,setup:api=>{api.registryMode='managed';api.devices={};}}));

test('USB gain always requests readback and disables the optional verification toggle',async()=>visit(async(page,api)=>{
 await page.locator('.verification summary').click();
 const verification=page.getByLabel('Read back after every change');
 assert.ok(await verification.isChecked());
 assert.ok(await verification.isDisabled());
 assert.match(await page.locator('#device-address').textContent(),/USB.*Automatic/);
 assert.ok(await page.locator(card('out8')+' .mute-toggle').isDisabled());
 await gain(page,'out8',-12);await waitOutcome(page);
 assert.deepEqual(api.posts().map(p=>p.body),[{channelId:'out8',parameter:'gain',value:-12,verify:true}]);
 assert.match(await page.locator(card('out8')+' .card-feedback').textContent(),/read back/);
},{setup:api=>{api.devices.main.transport='usb';}}));
test('phone view fits 360px, supports touch-sized controls and filters channel groups',async()=>visit(async(page,api)=>{
 assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
 const refresh=page.getByRole('button',{name:'Refresh',exact:true});
 assert.match(await refresh.getAttribute('title')??'',/settings/i);
 const refreshBounds=await refresh.boundingBox();
 assert.ok(refreshBounds.width>=44 && refreshBounds.height>=44);
 await refresh.press('Enter');
 await until(()=>api.posts().some(post=>post.path==='/api/v1/dsps/main/refresh'));
 await page.getByRole('button',{name:'Outputs',exact:true}).click();assert.equal(await page.locator('.channel-group:not([hidden]) .channel-card').count(),8);
 const bounds=await page.locator(card('out8')+' .mute-toggle').boundingBox();assert.ok(bounds.height>=44);
 if(process.env.DSP408_BROWSER_EVIDENCE_DIR){await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .meter-state').textContent==='Live level');await page.screenshot({path:process.env.DSP408_BROWSER_EVIDENCE_DIR+'/phone.png',fullPage:false});await page.locator(card('out8')).scrollIntoViewIfNeeded();await page.screenshot({path:process.env.DSP408_BROWSER_EVIDENCE_DIR+'/phone-channel.png'});}
},{width:360,height:800}));
test('normal gain previews locally and submits one ACK-only change on release',async()=>visit(async(page,api)=>{
 await gain(page,'out8',-12.34,'input');assert.equal(api.posts().length,0);
 assert.match(await page.locator(card('out8')+' .gain-evidence').textContent(),/Preview/);
 await gain(page,'out8',-12.34);await waitOutcome(page);
 assert.equal(api.posts().length,1);assert.equal(api.posts()[0].body.verify,false);
 assert.match(await page.locator(card('out8')+' .gain-value').textContent(),/−12.3/);
 assert.match(await page.locator('#snapshot-status').textContent(),/Changed/);
}));
test('strict verification disables inferred mappings; normal mode is ACK-only and resets per device',async()=>visit(async(page,api)=>{
 await strictVerification(page);assert.ok(await page.locator(card('out1')+' .mute-toggle').isDisabled());
 await page.getByLabel('Read back after every change').uncheck();
 await page.locator(card('out1')+' .mute-toggle').click();await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('ACK only'));
 assert.equal(api.posts().length,1);assert.equal(api.posts()[0].body.verify,false);
 assert.match(await page.locator(card('out1')+' .card-feedback').textContent(),/ACK received/);
 await page.selectOption('#device-select','second');await page.waitForFunction(()=>document.querySelector('#device-address').textContent.includes('192.0.2.11'));
 assert.equal(await page.getByLabel('Read back after every change').isChecked(),false);
}));
test('delay changes require Apply and blank input never becomes zero',async()=>visit(async(page,api)=>{
 const input=page.getByLabel('Out8 delay in milliseconds');await input.fill('');assert.equal(api.posts().length,0);
 await page.getByRole('button',{name:'Apply Out8 delay',exact:true}).click();assert.equal(api.posts().length,0);
 await input.fill('21.25');assert.equal(api.posts().length,0);await page.getByRole('button',{name:'Apply Out8 delay',exact:true}).click();await waitOutcome(page);
 assert.equal(api.posts()[0].body.value,21.25);assert.equal(api.posts().length,1);
}));
test('remote edit during a draft is a visible conflict instead of an overwrite',async()=>visit(async(page,api)=>{
 await gain(page,'out8',-12,'input');api.devices.main.channels[11].gainDb=-3;
 await gain(page,'out8',-12);await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('changed elsewhere'));
 assert.equal(api.posts().length,0);assert.match(await page.locator(card('out8')+' .gain-value').textContent(),/−3.0/);
}));
test('uncertain result blocks further writes until explicit full refresh',async()=>visit(async(page,api)=>{
 api.writeMode='uncertain';await gain(page,'out8',-12);await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('uncertain'));
 assert.ok(await page.locator(card('out8')+' .gain-slider').isDisabled());assert.equal(api.posts().length,1);
 await page.getByRole('button',{name:'Refresh',exact:true}).click();await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-slider').disabled===false);
 assert.equal(api.posts().filter(p=>p.path.endsWith('/parameters/write')).length,1);
 assert.equal(api.posts().filter(p=>p.path.endsWith('/refresh')).length,1);
}));
test('lost POST response is not replayed and recovery is explicit',async()=>visit(async(page,api)=>{
 api.writeMode='lost';await gain(page,'out8',-12);await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('uncertain'));
 assert.ok(await page.locator(card('out8')+' .mute-toggle').isDisabled());assert.equal(api.operations.length,1);
 assert.ok(api.posts().length>=1);assert.ok(api.posts().every(p=>p.body.value===-12));
}));
test('stale levels are historical and unknown firmware disables controls',async()=>visit(async(page,api)=>{
 api.staleMeters=true;await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .meter-state').textContent.includes('stale'));
 assert.ok(await page.locator(card('out8')).evaluate(e=>e.classList.contains('meter-stale')));
 api.unknownFirmware=true;await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('not recognized'));
 assert.ok(await page.locator(card('out8')+' .gain-slider').isDisabled());assert.equal(api.posts().length,0);
}));
test('keyboard gain changes use the same single-write path',async()=>visit(async(page,api)=>{
 await page.getByLabel('Out8 gain').focus();await page.keyboard.press('ArrowRight');await waitOutcome(page);
 assert.equal(api.posts().length,1);assert.equal(api.posts()[0].body.value,-5.9);
}));

test('a focused delay editor preserves the displayed baseline across remote updates',async()=>visit(async(page,api)=>{
 const input=page.getByLabel('Out8 delay in milliseconds');await input.focus();
 api.devices.main.channels[11].delayMs=30;api.devices.main.channels[11].gainDb=-9;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−9.0'));
 assert.equal(await input.inputValue(),'20');
 await input.fill('25');await page.getByRole('button',{name:'Apply Out8 delay',exact:true}).click();
 await page.waitForFunction(()=>!document.querySelector('#notice').hidden);
 assert.match(await page.locator('#notice').textContent(),/changed elsewhere/);assert.equal(api.posts().length,0);
}));

test('optional verification explicitly requests and displays a fresh readback',async()=>visit(async(page,api)=>{
 await strictVerification(page);await gain(page,'out8',-12);await waitOutcome(page);
 assert.equal(api.posts()[0].body.verify,true);assert.match(await page.locator(card('out8')+' .card-feedback').textContent(),/read back/);
}));
test('unknown mute is an explicit set-mute action without inventing an initial value',async()=>visit(async(page,api)=>{
 api.devices.main.channels[4].muted=null;api.devices.main.channels[4].gainDb=-9;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out1"] .gain-value').textContent.includes('−9.0'));
 const button=page.locator(card('out1')+' .mute-toggle');assert.match(await button.textContent(),/Set mute/);
 await button.click();await waitOutcome(page);assert.equal(api.posts()[0].body.value,true);assert.equal(api.posts()[0].body.verify,false);
}));
test('controlled browser/server jitter stays distinct from backend work',async()=>visit(async(page,api)=>{
 api.linkJitter=[20,120,35,180];api.backendDelayMs=60;
 const started=performance.now();await gain(page,'out8',-12);await waitOutcome(page);
 const feedbackMs=performance.now()-started;const timing=await page.locator('#timing-status').textContent();
 assert.equal(api.operations.length,1);assert.ok(feedbackMs<2000);assert.match(timing,/server/);
 profiles.push({scenario:'HTTP jitter20..180ms plus backend60ms',feedbackMs,timing,httpPosts:api.posts().length,logicalWrites:api.operations.length});
}));
test('a simulated 30-second lost/delayed reply becomes uncertainty within the browser deadline',async()=>visit(async(page,api)=>{
 api.replyDelayMs=30000;api.backendDelayMs=60;
 const started=performance.now();await gain(page,'out8',-12);
 await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('uncertain'));
 const feedbackMs=performance.now()-started;assert.ok(feedbackMs<4500);assert.equal(api.operations.length,1);
 assert.ok(await page.locator(card('out8')+' .gain-slider').isDisabled());
 profiles.push({scenario:'HTTP reply held30000ms after processing',feedbackMs,logicalWrites:api.operations.length,outcome:'UNCERTAIN; controls blocked; no application retry'});
}));

test('gain keyboard steps follow half-decibel resolution below -20dB',async()=>visit(async(page,api)=>{
 api.devices.main.channels[11].gainDb=-25;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−25.0'));
 await page.getByLabel('Out8 gain').focus();
 for(const expected of ['−24.5','−24.0','−23.5']){
  await page.keyboard.press('ArrowRight');
  await page.waitForFunction(value=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes(value)&&!document.querySelector('[data-channel="out8"] .gain-slider').disabled,expected,{timeout:5000});
 }
 assert.deepEqual(api.operations.map(o=>o.value),[-24.5,-24,-23.5]);
}));
test('gain keyboard changes cross the -20dB resolution boundary in both directions',async()=>visit(async(page,api)=>{
 api.devices.main.channels[11].gainDb=-20.5;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−20.5'));
 await page.getByLabel('Out8 gain').focus();
 for(const [key,expected] of [['ArrowRight','−20.0'],['ArrowRight','−19.9'],['ArrowLeft','−20.0'],['ArrowLeft','−20.5']]){
  await page.keyboard.press(key);
  await page.waitForFunction(value=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes(value)&&!document.querySelector('[data-channel="out8"] .gain-slider').disabled,expected,{timeout:5000});
 }
 assert.deepEqual(api.operations.map(o=>o.value),[-20,-19.9,-20,-20.5]);
}));

test('a 30-second preflight stall times out before any control command is submitted',async()=>visit(async(page,api)=>{
 api.channelDelayMs=30000;const started=performance.now();await gain(page,'out8',-12);
 await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('timed out'));
 const feedbackMs=performance.now()-started;assert.ok(feedbackMs<3500);assert.equal(api.operations.length,0);assert.equal(api.posts().length,0);
 profiles.push({scenario:'HTTP preflight held30000ms',feedbackMs,logicalWrites:0,outcome:'Not submitted; controls paused'});
}));


test('live stream pushes controls and meters without repeated snapshot or meter GETs',async()=>visit(async(page,api)=>{
 await page.waitForFunction(()=>document.querySelector('#live-status')?.textContent.includes('Live updates'));
 const reads=api.requests.filter(r=>r.method==='GET'&&/control-state|capabilities|channels|settings-cache|meters/.test(r.path)).length;
 api.devices.main.channels[11].gainDb=-8;api.meterLevel=-30;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−8.0'));
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .meter-number').textContent.includes('−19.0'));
 assert.equal(api.streams.size,1);assert.equal(api.requests.filter(r=>r.method==='GET'&&/control-state|capabilities|channels|settings-cache|meters/.test(r.path)).length,reads);
}));
test('stream loss pauses controls and reconnects with fresh state without replaying a command',async()=>visit(async(page,api)=>{
 api.suppressEvents=true;api.dropStreams();
 await page.waitForFunction(()=>document.querySelector('#live-status')?.textContent.includes('Reconnecting'));
 assert.ok(await page.locator(card('out8')+' .gain-slider').isDisabled());
 assert.match(await page.locator(card('out8')+' .meter-state').textContent(),/stale/);
 api.devices.main.channels[11].gainDb=-9;api.suppressEvents=false;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−9.0')&&!document.querySelector('[data-channel="out8"] .gain-slider').disabled);
 assert.equal(api.posts().length,0);assert.equal(api.streams.size,1);
}));
test('hidden pages release the stream and reopen one current binding on return',async()=>visit(async(page,api)=>{
 await page.evaluate(()=>{Object.defineProperty(document,'hidden',{configurable:true,get:()=>true});document.dispatchEvent(new Event('visibilitychange'));});
 await new Promise(r=>setTimeout(r,200));assert.equal(api.streams.size,0);
 api.devices.main.channels[11].gainDb=-10;
 await page.evaluate(()=>{Object.defineProperty(document,'hidden',{configurable:true,get:()=>false});document.dispatchEvent(new Event('visibilitychange'));});
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−10.0')&&!document.querySelector('[data-channel="out8"] .gain-slider').disabled);
 assert.equal(api.streams.size,1);assert.equal(api.posts().length,0);
}));
test('unsupported SSE uses the existing polling compatibility path',async()=>visit(async(page,api)=>{
 await page.waitForFunction(()=>document.querySelector('#live-status')?.textContent.includes('Polling compatibility'));
 api.devices.main.channels[11].gainDb=-11;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−11.0'));
 assert.equal(api.streams.size,0);assert.ok(api.requests.some(r=>r.path.endsWith('/meters')));
},{setup:api=>{api.sseUnsupported=true;api.controlStateUnsupported=true;}}));
test('late older push and late ACK cannot overwrite newer state',async()=>visit(async(page,api)=>{
 api.replyDelayMs=800;await gain(page,'out8',-12);
 await until(()=>api.operations.length===1);
 api.devices.main.channels[11].gainDb=-2;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−2.0'));
 await waitOutcome(page);assert.match(await page.locator(card('out8')+' .gain-value').textContent(),/−2.0/);
 api.suppressEvents=true;
 api.push('state',{dspId:'main',instanceId:'fixture-main-1',revision:0,connected:true,channels:[],capabilities:{connected:true,channels:[]},settingsCache:{phase:'READY',ready:true}});
 await new Promise(r=>setTimeout(r,150));assert.match(await page.locator(card('out8')+' .gain-value').textContent(),/−2.0/);
}));
test('same-ID replacement clears an old draft and never sends it to the replacement',async()=>visit(async(page,api)=>{
 await gain(page,'out8',-12,'input');
 api.devices.main={...api.devices.main,instanceId:'fixture-main-2',revision:0,fingerprint:undefined,channels:structuredClone(api.devices.main.channels)};
 api.devices.main.channels[11].gainDb=-3;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value')?.textContent.includes('−3.0'));
 assert.doesNotMatch(await page.locator(card('out8')+' .gain-evidence').textContent(),/Preview/);assert.equal(api.posts().length,0);
}));
test('two browser clients racing one revision produce one write and one unsent conflict',async()=>visit(async(page,api)=>{
 const other=await page.context().newPage();await other.goto(api.url+'/app/');await other.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-slider')?.disabled===false);
 let release;api.writeGate=new Promise(r=>{release=r;});
 await Promise.all([gain(page,'out8',-12),gain(other,'out8',-9)]);
 await until(()=>api.posts().length===2);release();
 await page.waitForFunction(()=>!document.querySelector('[data-channel="out8"] .gain-slider').disabled);
 await other.waitForFunction(()=>!document.querySelector('[data-channel="out8"] .gain-slider').disabled);
 assert.equal(api.operations.length,1);assert.equal(api.posts().length,2);
 const messages=(await page.locator('#notice').textContent())+' '+(await other.locator('#notice').textContent());assert.match(messages,/not sent/);assert.doesNotMatch(messages,/uncertain/);
 await other.close();
}));
test('rapid slider releases stay bounded and never form a delayed command queue',async()=>visit(async(page,api)=>{
 let release;api.writeGate=new Promise(resolve=>{release=resolve;});
 try {
  await gain(page,'out8',-12);
  await until(()=>api.posts().length===1);
  await page.locator(card('out8')+' .gain-slider').evaluate(input=>{
   for(let n=1;n<25;n++){
    input.value=String(-12+n/10);
    input.dispatchEvent(new Event('change',{bubbles:true}));
   }
  });
  assert.equal(api.posts().length,1);
 } finally {release();}
 await waitOutcome(page);
 await page.waitForFunction(()=>!document.querySelector('[data-channel="out8"] .gain-slider').disabled);
 assert.equal(api.operations.length,1);assert.equal(api.posts().length,1);
}));


test('empty selection keeps one devices-only stream and adopts an added processor',async()=>visit(async(page,api)=>{
 await page.waitForFunction(()=>document.querySelector('#live-status').textContent.includes('Live updates'));
 await new Promise(r=>setTimeout(r,350));assert.equal(api.streams.size,1);
 assert.equal(api.requests.filter(r=>r.path==='/api/v1/events').length,1);
 api.devices.main=api.savedDevice;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-slider')?.disabled===false);
 assert.equal(api.streams.size,1);assert.equal(api.posts().length,0);
},{ready:false,setup:api=>{api.savedDevice=api.devices.main;api.devices={};}}));
test('replacement while cached preflight is pending cannot send the old draft',async()=>visit(async(page,api)=>{
 api.channelDelayMs=500;await gain(page,'out8',-12);
 api.devices.main={...api.devices.main,instanceId:'fixture-main-2',revision:0,fingerprint:undefined,channels:structuredClone(api.devices.main.channels)};
 api.devices.main.channels[11].gainDb=-3;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value')?.textContent.includes('−3.0'));
 await new Promise(r=>setTimeout(r,650));assert.equal(api.posts().length,0);assert.equal(api.operations.length,0);
}));
test('pushed READY cache cannot erase an uncertain command outcome',async()=>visit(async(page,api)=>{
 api.writeMode='lost';await gain(page,'out8',-12);
 await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('uncertain'));
 api.devices.main.cache='READY';api.devices.main.channels[11].gainDb=-4;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .gain-value').textContent.includes('−4.0'));
 assert.ok(await page.locator(card('out8')+' .gain-slider').isDisabled());assert.match(await page.locator('#notice').textContent(),/uncertain/);assert.equal(api.operations.length,1);
}));

test('a new conflict supersedes the previous ACK in channel feedback',async()=>visit(async(page,api)=>{
 await gain(page,'out8',-12);await waitOutcome(page);
 await page.waitForFunction(()=>!document.querySelector('[data-channel="out8"] .gain-slider').disabled);
 await gain(page,'out8',-11,'input');api.devices.main.channels[11].gainDb=-3;
 await gain(page,'out8',-11);
 await page.waitForFunction(()=>document.querySelector('#notice').textContent.includes('changed elsewhere'));
 assert.match(await page.locator(card('out8')+' .card-feedback').textContent(),/conflict/i);assert.equal(api.operations.length,1);
}));

test('a processor deleted while hidden is replaced by a current selection on return',async()=>visit(async(page,api)=>{
 await page.evaluate(()=>{Object.defineProperty(document,'hidden',{configurable:true,get:()=>true});document.dispatchEvent(new Event('visibilitychange'));});
 delete api.devices.main;
 await page.evaluate(()=>{Object.defineProperty(document,'hidden',{configurable:true,get:()=>false});document.dispatchEvent(new Event('visibilitychange'));});
 await page.waitForFunction(()=>document.querySelector('#device-select').value==='second'&&document.querySelector('[data-channel="out8"] .gain-slider')?.disabled===false,null,{timeout:4000});
 assert.match(await page.locator(card('out8')+' .gain-value').textContent(),/−3.0/);assert.equal(api.posts().length,0);assert.equal(api.streams.size,1);
}));

function classicOutputs(api, firmware='DSP408 V0104') {
 const device=api.devices.main;
 device.firmware=firmware;
 if(/^DSP20[46]/.test(firmware)) {
  const outputs=Number(firmware[5]);
  device.channels=device.channels.filter(c=>c.index<2||c.index>=4&&c.index<4+outputs);
  device.cache='METER_ONLY';
 }
 device.crossovers={};device.links=[];
 for(const c of device.channels) {
  device.crossovers[c.id]={highPass:{frequencyHz:100,slope:'LR -24',bypass:false},
   lowPass:{frequencyHz:2000,slope:null,bypass:true},lanWriteSupported:true};
  device.links.push({channelId:c.id,ownerId:c.id,memberIds:[c.id],storedMask:1<<(c.index<4?c.index:c.index-4)});
 }
}

for(const firmware of ['DSP408 V0104','DSP206 V0104P']) {
 test(firmware+' checks the opposite pass and current group before crossover edits',async()=>visit(async(page,api)=>{
  const panel=page.locator(card('out2')+' .crossover-readback');
  await panel.locator('summary').click();
  const hz=panel.getByLabel('Cutoff (Hz)'),apply=panel.getByRole('button',{name:'Apply crossover'});
  await hz.waitFor({timeout:2000});
  await hz.fill('240');
  api.devices.main.crossovers.out2.lowPass.frequencyHz=1300;
  await apply.click();
  await panel.getByText(/changed.*review/i).waitFor();
  assert.equal(api.posts().length,0);
  await hz.fill('250');await apply.click();
  await panel.getByText(/read back from DSP/i).waitFor();
  assert.deepEqual(api.posts().map(r=>[r.path,r.body]),
   [['/api/v1/dsps/main/channels/out2/crossover/hp',{hz:250,slope:'LR -24',bypass:false}]]);
  api.devices.main.links.find(c=>c.channelId==='out2').memberIds=['out2','out3'];
  await hz.fill('300');await apply.click();
  await panel.getByText(/linked.*Out3/i).waitFor();
  assert.ok(await apply.isDisabled());
  assert.equal(api.posts().length,1);
 },{ready:false,setup:api=>classicOutputs(api,firmware)}));
}

test('output comparison selects physical outputs and clears failed readbacks',async()=>visit(async(page,api)=>{
 const panel=page.locator('#output-comparison');
 await panel.locator('summary').click({timeout:2000});
 await panel.getByRole('cell',{name:'Out6',exact:true}).waitFor();
 assert.equal(await panel.getByRole('checkbox').count(),6);
 await panel.getByRole('checkbox',{name:'Out2',exact:true}).uncheck();
 assert.equal(await panel.getByRole('cell',{name:'Out2',exact:true}).count(),0);
 let release;
 const delayed=new Promise(resolve=>{release=resolve;});
 await page.route('**/channels/out1/crossover',async route=>{await delayed;await route.continue();});
 api.devices.main.rejectCrossover=true;
 try {
  await panel.getByRole('button',{name:'Read outputs'}).click();
  assert.equal(await panel.getByRole('cell',{name:'Reading…',exact:true}).count(),10);
  assert.equal(await panel.getByText('100.0 Hz · LR -24',{exact:true}).count(),0);
 } finally {release();}
 await panel.getByRole('status').getByText('6 output readbacks unavailable').waitFor();
 assert.equal(await panel.getByText('100.0 Hz · LR -24',{exact:true}).count(),0);
 assert.equal(api.posts().length,0);
},{ready:false,setup:api=>classicOutputs(api,'DSP206 V0104P')}));

test('native presets and channel names require input validation, confirmation and a current control revision',async()=>visit(async(page,api)=>{
 const panel=page.locator('#presets');
 await panel.locator('summary').click({timeout:2000});
 await panel.getByLabel('Preset slot').selectOption('U19');
 await panel.getByLabel('Preset name').fill('Stage');
 page.once('dialog',dialog=>dialog.dismiss());
 await panel.getByRole('button',{name:'Store preset'}).click();assert.equal(api.posts().length,0);
 page.once('dialog',dialog=>dialog.accept());
 await panel.getByRole('button',{name:'Store preset'}).click();
 await panel.getByText(/U19.*Stage.*confirmed/i).waitFor();
 await panel.getByLabel('Preset slot').selectOption('F00');
 assert.ok(await panel.getByRole('button',{name:'Store preset'}).isDisabled());
 page.once('dialog',dialog=>dialog.accept());
 await panel.getByRole('button',{name:'Load preset'}).click();
 await panel.getByText(/F00.*loaded/i).waitFor();
 const download=page.waitForEvent('download');
 await panel.getByRole('button',{name:'Export snapshot'}).click();assert.match((await download).suggestedFilename(),/\.json$/);
 const rename=page.locator(card('out8')+' .channel-rename');
 await rename.locator('summary').click();
 await rename.getByLabel('Channel name').fill('Föhn');
 await rename.getByRole('button',{name:'Save name'}).click();
 assert.equal(api.posts().length,2);
 await rename.getByLabel('Channel name').fill('Sub');
 page.once('dialog',dialog=>dialog.accept());await rename.getByRole('button',{name:'Save name'}).click();
 await rename.getByText(/Sub.*confirmed/i).waitFor();
 assert.deepEqual(api.posts().map(r=>r.path.split('/main')[1]),['/preset/store','/preset/load','/channels/out8/name']);
 assert.ok(api.posts().every(r=>/^"fixture-main-1\.\d+"$/.test(r.ifMatch)));
},{setup:api=>{api.devices.main.channels.at(-1).storedName='Out8';}}));

test('FIR408 crossover comparison is read-only on the full profile',async()=>visit(async(page,api)=>{
 const panel=page.locator(card('out2')+' .crossover-readback');
 await panel.locator('summary').click({timeout:2500});
 await panel.getByText('100.0 Hz · LR -24',{exact:true}).waitFor();
 assert.ok(await panel.locator('form').isHidden());assert.equal(api.posts().length,0);
},{setup:api=>classicOutputs(api,'FIR408 V0113P')}));

test('a newer control revision cancels a reviewed native recall',async()=>visit(async(page,api)=>{
 const panel=page.locator('#presets');await panel.locator('summary').click();await panel.getByLabel('Preset slot').selectOption('U02');
 api.devices.main.channels.at(-1).delayMs=123;
 await page.waitForFunction(()=>document.querySelector('[data-channel="out8"] .delay-input').value==='123');
 page.once('dialog',dialog=>dialog.accept());await panel.getByRole('button',{name:'Load preset'}).click();
 await panel.getByText(/settings changed/i).waitFor();assert.equal(api.posts().length,0);
}));

test('USB full settings offer JSON export and keep native writes and rename unavailable',async()=>visit(async(page,api)=>{
 await page.locator('#presets summary').click();
 assert.ok(await page.locator('#presets .preset-export').isVisible());
 assert.ok(await page.locator('#presets form').isHidden());
 assert.ok(await page.locator(card('out8')+' .channel-rename').isHidden());
 assert.equal(api.posts().length,0);
},{ready:false,setup:api=>{api.devices.main.transport='usb';}}));

test('EN and DE switch in place, keep drafts and device names, and localize confirmations',async()=>visit(async(page,api)=>{
 const language=page.getByRole('combobox',{name:'Language'});
 assert.equal(await language.inputValue({timeout:1500}),'en');
 const preset=page.locator('#presets'),rename=page.locator(card('out8')+' .channel-rename');
 await preset.locator('summary').click();
 await preset.getByLabel('Preset slot').selectOption('U19');
 await preset.getByLabel('Preset name').fill('Mute');
 await language.selectOption('de');
 assert.equal(await page.locator('html').getAttribute('lang'),'de');
 assert.equal(await preset.getByLabel('Preset-Name').inputValue(),'Mute');
 await page.getByRole('button',{name:'Trennen',exact:true}).waitFor();
 await page.getByLabel('Out2 Verstärkung',{exact:true}).waitFor();
 const dialogText=[];
 page.once('dialog',async d=>{dialogText.push(d.message());await d.accept();});
 await preset.getByRole('button',{name:'Preset speichern'}).click();
 await preset.getByText('U19 · Mute bestätigt').waitFor();
 assert.equal(dialogText[0],'U19 auf main mit den aktuellen Einstellungen als „Mute“ überschreiben?');
 const filter=page.locator(card('out2')+' .crossover-readback');
 await filter.locator('summary').click();
 await filter.getByLabel('Grenzfrequenz (Hz)').fill('220');
 assert.equal(await filter.getByLabel('Flankensteilheit (dB/Oktave)').inputValue(),'LR -24');
 await page.locator('#channel-links summary').click();
 await page.locator('#channel-links').getByRole('cell',{name:'Unabhängig'}).first().waitFor();
 const compare=page.locator('#output-comparison');await compare.locator('summary').click();
 await compare.getByRole('cell',{name:'100.0 Hz · LR -24',exact:true}).first().waitFor();
 await rename.locator('summary').click();await rename.getByLabel('Kanalname').fill('Ä');
 await rename.getByRole('button',{name:'Namen speichern'}).click();
 await rename.getByRole('alert').getByText('1 bis 8 druckbare ASCII-Zeichen verwenden.').waitFor();
 await rename.getByLabel('Kanalname').fill('Gain');
 page.once('dialog',async d=>{dialogText.push(d.message());await d.accept();});
 await rename.getByRole('button',{name:'Namen speichern'}).click();
 await rename.getByText('Gain bestätigt').waitFor();assert.ok(dialogText[1].includes('von „Output“ in „Gain“ umbenennen'));
 assert.equal(await page.locator(card('out8')+' .channel-name').textContent(),'Out8 · Gain');
 const posts=api.posts().length;
 await page.getByLabel('Sprache',{exact:true}).selectOption('en');
 await rename.getByText('Gain confirmed',{exact:true}).waitFor();
 assert.equal(await filter.getByLabel('Cutoff (Hz)').inputValue(),'220');
 await page.getByLabel('Language',{exact:true}).selectOption('de');await page.reload();
 await page.getByRole('button',{name:'Trennen',exact:true}).waitFor();
 assert.equal(await page.getByLabel('Sprache',{exact:true}).inputValue(),'de');
 await page.getByLabel('Sprache',{exact:true}).selectOption('en');
 assert.equal(await page.title(),'DSP Raider — Signal control');
 await page.getByRole('button',{name:'Disconnect',exact:true}).waitFor();
 assert.equal(api.posts().length,posts);
 await page.evaluate(()=>localStorage.setItem('dsp408.language','invalid-choice'));await page.reload();
 assert.equal(await page.getByLabel('Language',{exact:true}).inputValue(),'en');
},{setup:api=>{classicOutputs(api);api.devices.main.channels.at(-1).storedName='Output';}}));

test('German mobile test tone keeps source IDs, reports readback errors and switches the existing status',async()=>visit(async(page,api)=>{
 await page.getByLabel('Language').selectOption('de');
 const panel=page.locator('#test-tone');await panel.getByText('Testton',{exact:true}).click();
 await panel.getByText('Rosa Rauschen · 25 Hz gespeichert',{exact:true}).waitFor();
 const source=panel.getByLabel('Testtonquelle');await source.selectOption('whitenoise');
 assert.equal(await source.locator('option:checked').textContent(),'Weißes Rauschen');
 await panel.getByRole('button',{name:'Testton übernehmen'}).click();
 await panel.getByText('Testton konnte nicht zurückgelesen werden',{exact:true}).waitFor();
 assert.deepEqual(api.posts().map(r=>r.body),[{source:'whitenoise'}]);
 assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth));
 await page.getByLabel('Sprache').selectOption('en');
 await panel.getByText('Test tone readback failed',{exact:true}).waitFor();
 assert.equal(api.posts().length,1);
},{width:360,ready:false,setup:api=>{compactToneSetup(api);api.devices.main.rejectTone=true;}}));

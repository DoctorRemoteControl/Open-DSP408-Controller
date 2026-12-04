import {test,before,after} from 'node:test';
import assert from 'node:assert/strict';
import {chromium} from 'playwright-core';
import {fixture} from './fixture.mjs';
let browser;
before(async()=>{browser=await chromium.launch({headless:true,executablePath:process.env.DSP408_BROWSER_BIN});});
after(()=>browser?.close());
async function visit(t,{setup=()=>{},locale='en',width=1200,height=850}={}) {
  const api=await fixture();
  const context=await browser.newContext({viewport:{width,height},locale});
  t.after(async()=>{await context.close();await api.close();});
  const page=await context.newPage();page.setDefaultTimeout(6000);
  const errors=[];page.on('pageerror',e=>errors.push(e.message));t.after(()=>assert.deepEqual(errors,[]));
  setup(api);await page.goto(api.url+'/app/');
  return {api,page};
}
const strip=id=>'#view-overview .channel[data-channel="'+id+'"]';
const ready=page=>page.waitForFunction(()=>document.querySelector('#connection')?.dataset.state==='online',null,{timeout:7000});
function compact(api){
  const d=api.devices.main;
  d.firmware='DSP206 V0104';d.cache='METER_ONLY';d.compactScalars=true;
  d.channels=d.channels.filter(c=>c.index<2||c.index>=4&&c.index<10);
  d.channels.forEach(c=>c.compactPeqAvailable=true);
  d.peq=Object.fromEntries(d.channels.map(c=>[c.id,{id:c.id,input:c.index<2,compactBandWritable:true,
    bands:Array.from({length:c.index<2?8:9},(_,i)=>({bandIndex:i+1,frequencyHz:100*(i+1),q:1,gainDb:-1,
      filterType:'Peak',bypass:false}))}]));
}
test('the Java console paints its settings symbol under the same-origin image policy',async t=>{
  const {page}=await visit(t);
  await ready(page);
  const settings=page.locator('#nav-diagnostics');
  const gear=await settings.screenshot();
  await settings.evaluate(button=>{button.dataset.icon='close';});
  const close=await settings.screenshot();
  assert.ok(!gear.equals(close),'The local icon sheet must paint distinct symbols');
});
test('normal Java URL displays the shared mixer and sends a gain change only to Out8',async t=>{
  const {api,page}=await visit(t,{setup(api){api.devices.main.channels.at(-1).storedName='Main R';}});
  await ready(page);
  assert.equal(await page.locator('#view-overview .channel').count(),12);
  assert.equal(await page.locator(strip('Out8')+' .name-text').innerText(),'Main R');
  await page.locator(strip('Out8')+' .level').filter({hasText:/13[.,]0/}).waitFor();
  assert.deepEqual(api.posts(),[]);
  await page.locator(strip('Out8')+' .strip-disclosure').click();
  assert.deepEqual(api.posts(),[]);
  const [result]=await Promise.all([
    page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/parameters/write')),
    page.locator(strip('Out8')+' input[type=range]').fill('208'),
  ]);
  assert.equal((await result.json()).status,'ACKNOWLEDGED');
  await page.getByText('Command accepted · Readback pending').waitFor();
  const [write]=api.posts();
  assert.equal(api.posts().length,1);
  assert.equal(write.body.channelId,'out8');assert.equal(write.body.value,-7.2);
  assert.match(write.ifMatch,/^"fixture-main-1\.\d+"$/);assert.match(write.requestKey,/^[0-9a-f]{32}$/);
  assert.ok(api.requests.every(r=>!r.path.includes('/cgi-')));
});
test('Java console plots the named FIR read from the selected input',async t=>{
  const {api,page}=await visit(t,{setup(api){
    const coefficients=Array(512).fill(0);coefficients[0]=0.7;coefficients[3]=0.3;
    api.devices.main.firNames={inb:'FIRRGT'};
    api.devices.main.firCoefficients={inb:coefficients};
  }});
  await ready(page);
  await page.locator('#nav-inputs').click();
  await page.locator('button[data-channel-tab=InB]').click();
  await page.getByRole('button',{name:'View FIR curve'}).click();
  const dialog=page.getByRole('dialog',{name:'FIR curve · InB'});
  await dialog.getByText('Stored FIR name · “FIRRGT”').waitFor();
  await dialog.getByRole('img',{name:'Filter gain (dB) by frequency (Hz)'}).waitFor();
  assert.equal(api.requests.filter(r=>r.path.endsWith('/channels/inb/fir-backup')).length,1);
  assert.deepEqual(api.posts(),[]);
});
test('monitor renders the selected processor and exposes shared read-only PEQ in German on landscape phone',async t=>{
  const {page,api}=await visit(t,{setup(api){compact(api);api.readOnly=true;},width:820,height:390,locale:'de-DE'});
  await ready(page);
  assert.equal(await page.locator('.channel-led').count(),8);
  assert.equal(await page.locator('#nav-outputs').innerText(),'Ausgänge');
  assert.equal(await page.locator(strip('Out6')+' .mute').isVisible(),false);
  await page.locator('#nav-outputs').click();
  await page.locator('button[data-channel-tab=Out6]').click();
  await page.locator('#nav-eq').click();
  assert.equal(await page.locator('button[data-channel-tab][aria-current=page]').getAttribute('data-channel-tab'),'Out6');
  await page.locator('#view-eq .eq-inline canvas').waitFor();
  await page.locator('.eq-point').first().waitFor();
  assert.equal(await page.locator('.eq-point').count(),9);
  assert.ok(await page.locator('.eq-editor input').first().isDisabled());
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
  assert.deepEqual(api.posts(),[]);
});
test('compact matrix grid preserves other routes across native readbacks and edits an inactive gain',async t=>{
  const {api,page}=await visit(t,{setup(api){
    compact(api);
    const d=api.devices.main;
    d.matrix={};
    for(const channel of d.channels.filter(c=>c.id.startsWith('out'))){
      channel.compactMatrixAvailable=true;
      d.matrix[channel.id]={id:channel.id,compactWritable:true,routeMask:1,routedInputIds:['ina'],
        crosspoints:[{inputId:'ina',gainDb:-3},{inputId:'inb',gainDb:-6}]};
    }
  }});
  await ready(page);
  await page.locator('#nav-routing').click();
  const point=page.locator('td[data-output="Out6"][data-input="InB"]');
  const toggle=point.locator('button.routing-point');
  await toggle.click();
  await point.locator('[aria-pressed=true]').waitFor();
  assert.deepEqual(api.devices.main.matrix.out6.routedInputIds,['ina','inb']);
  await toggle.click();
  await point.locator('[aria-pressed=false]').waitFor();
  assert.deepEqual(api.devices.main.matrix.out6.routedInputIds,['ina']);
  const gain=point.locator('button.routing-level');
  await gain.click();
  const editor=point.getByRole('spinbutton');
  await editor.fill('-20.9');
  await editor.press('Enter');
  await gain.filter({hasText:'-20.5'}).waitFor();
  assert.deepEqual(api.posts().map(r=>r.body),[
    {output:'out6',inputs:['ina','inb']},{output:'out6',inputs:['ina']},{output:'out6',input:'inb',db:-20.5},
  ]);
  assert.deepEqual(api.devices.main.matrix.out6.routedInputIds,['ina']);
  assert.equal(api.devices.main.matrix.out5.crosspoints[1].gainDb,-6);
});
test('a managed server registers a USB target through the console management action',async t=>{
  const {page,api}=await visit(t,{setup(api){api.registryMode='managed';api.devices={};}});
  await page.getByRole('button',{name:'Manage devices'}).click();
  await page.waitForURL('**/registry.html');
  await page.locator('[name=id]').fill('mini-usb');await page.selectOption('[name=transport]','usb');
  await page.locator('[name=usbDevice]').fill('/dev/hidraw-test');
  await page.getByRole('button',{name:'Register',exact:true}).click();
  await page.waitForURL('**/app/');await page.locator('#host-connect').waitFor();
  assert.deepEqual(api.posts().map(r=>r.body),[{id:'mini-usb',transport:'usb',usbDevice:'/dev/hidraw-test',autoConnect:false}]);
});
test('switching a registered processor preserves the first connection and applies a confirmed native preset on the second',async t=>{
  const {page,api}=await visit(t,{setup(api){api.registryMode='managed';}});
  await ready(page);await page.locator('#active-device-trigger').click();
  await page.locator('#host-connection form select').last().selectOption('second');
  await page.locator('#host-connect').click();await ready(page);
  assert.equal(api.devices.main.connected,true);assert.deepEqual(api.posts(),[]);
  await page.locator('#open-presets').click();
  const panel=page.locator('#presets-panel');await panel.waitFor();
  await page.locator('#nav-common').click();await page.locator('#nav-overview').click();
  await page.locator('#open-presets').click();
  await page.locator('#open-presets[aria-current=page]').waitFor();
  await panel.getByRole('button',{name:'Read preset list'}).click();
  const userSlot=panel.locator('.preset-slot[data-slot=U09]');
  await userSlot.click();
  assert.equal(await userSlot.getAttribute('data-availability'),'unknown');
  assert.equal(await panel.getByLabel('Select preset').inputValue(),'U09');
  assert.deepEqual(api.posts(),[]);
  await panel.getByLabel('New preset name').fill('Hall');
  page.on('dialog',dialog=>dialog.accept());
  const write=page.waitForResponse(r=>r.url().endsWith('/second/preset/store'));
  await panel.getByRole('button',{name:'Save preset'}).click();
  assert.equal((await (await write).json()).confirmedName,'Hall');
  assert.match(api.posts()[0].ifMatch,/"fixture-second-/);
});
test('interrupted linked output edits resume only after a new deliberate confirmation',async t=>{
  const {api,page}=await visit(t,{setup(api){
    const d=api.devices.main;d.firmware='FIR408 V0115P';d.cache='METER_ONLY';
    d.links=d.channels.map(c=>({channelId:c.id,memberIds:[c.id],ownerId:c.id,storedMask:1}));
  }});
  page.on('dialog',d=>d.accept());await ready(page);
  await page.locator('#nav-outputs').click();await page.locator('#nav-channel').click();
  const panel=page.locator('.control-card').filter({has:page.getByRole('heading',{name:'Channel links',exact:true})});
  await panel.getByLabel('Bank').selectOption('outputs');
  await panel.getByLabel('Out2',{exact:true}).check();await panel.getByLabel('Out8',{exact:true}).check();
  await panel.getByRole('button',{name:'Review link edit'}).click();
  const apply=panel.getByRole('button',{name:'Apply or resume saved link edit'});
  await apply.waitFor();api.devices.main.loseLinkReply='before-headers';await apply.click();
  await panel.getByText(/The link plan is still saved/).waitFor();
  await page.reload();await ready(page);
  await page.locator('#nav-outputs').click();await page.locator('#nav-channel').click();
  await apply.waitFor();assert.equal(api.linkAttempts.length,1);
  await apply.click();await panel.getByText('Channel links confirmed by DSP readback.').waitFor();
  assert.equal(api.linkAttempts.length,2);
});

test('FIR USB Dynamics tab applies the reviewed output limiter ratio, timing and knee',async t=>{
  const {api,page}=await visit(t,{setup(api){
    const d=api.devices.main;d.transport='usb';d.usbProcessing={};
    d.links=d.channels.map(c=>({channelId:c.id,ownerId:c.id,memberIds:[c.id],storedMask:1}));
    for(const c of d.channels.filter(c=>c.id.startsWith('out'))){
      d.usbProcessing[c.id+'/limiter']=[{band:0,revision:'original-'+c.id,writable:true,
        values:{thresholdDb:-4,ratio:15,attackMs:5,releaseMs:100,kneeDb:1}}];
    }
  }});
  await ready(page);
  await page.locator('#nav-outputs').click();await page.locator('button[data-channel-tab=Out8]').click();
  await page.locator('.processor-tabs').getByRole('button',{name:'Limiter',exact:true}).click();
  const panel=page.locator('#channel-limiter');
  await panel.getByLabel('Threshold (dB)').fill('-7');
  await panel.getByLabel('Ratio',{exact:true}).selectOption('7');
  const posted=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/usb-processing/out8/limiter'));
  await panel.getByRole('button',{name:'Apply',exact:true}).click();
  assert.equal((await posted).status(),200);
  assert.deepEqual(api.posts().map(r=>r.body),[{band:0,revision:'original-out8',
    values:{thresholdDb:-7,ratio:7,attackMs:5,releaseMs:100,kneeDb:1}}]);
});

test('direct FIR USB overview applies InB gain with readback and locks grouped outputs',async t=>{
  const {api,page}=await visit(t,{setup(api){
    const d=api.devices.main;d.transport='usb';d.firmware='FIR408 V0113P';d.usbProcessing={};
    d.links=d.channels.map(c=>({channelId:c.id,ownerId:c.id,memberIds:[c.id]}));
    for(const row of d.links.slice(-2)){row.ownerId='out7';row.memberIds=['out7','out8'];}
  }});
  await ready(page);
  const input=page.locator(strip('InB'));
  await input.locator('.strip-disclosure').click();
  const slider=input.locator('input[type=range]');
  assert.deepEqual(await slider.evaluate(el=>[el.min,el.max,el.step]),['0','400','1']);
  // Native sliders publish input while dragging and change when the gesture ends.
  for (const [position,label] of [[80,'-20.0'],[81,'-19.9'],[79,'-20.5'],[70,'-25.0']]) {
    await slider.evaluate((el,target)=>{
      el.value=String(target);
      el.dispatchEvent(new Event('input',{bubbles:true}));
    },position);
    assert.equal(await slider.getAttribute('aria-valuetext'),label+' dB');
  }
  assert.deepEqual(api.posts(),[]);
  const [posted]=await Promise.all([
    page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/parameters/write')),
    slider.press('ArrowRight'),
  ]);
  const outcome=await posted.json();
  assert.equal(outcome.status,'VERIFIED');
  assert.equal(outcome.readback.value,-24.5);
  await input.getByText('Gain confirmed · -24.5 dB').waitFor();
  assert.equal(await slider.inputValue(),'71');
  assert.deepEqual(api.posts().map(r=>[r.body.channelId,r.body.value,r.body.verify]),[['inb',-24.5,true]]);
  assert.match(api.posts()[0].ifMatch,/^"fixture-main-1\.\d+"$/);
  assert.match(api.posts()[0].requestKey,/^[0-9a-f]{32}$/);
  const grouped=page.locator(strip('Out8'));
  await grouped.locator('.strip-disclosure').click();
  assert.equal(await grouped.locator('input[type=range]').isEnabled(),false);
});

test('FIR USB crossover verifies the edited IIR pass and FIR mode and reads the generator',async t=>{
  const {api,page}=await visit(t,{setup(api){
    const d=api.devices.main;d.transport='usb';d.firmware='FIR408 V0113P';d.usbProcessing={};
    d.links=d.channels.map(c=>({channelId:c.id,ownerId:c.id,memberIds:[c.id],storedMask:1}));
    for(const c of d.channels.filter(c=>c.index>=4)){
      d.usbProcessing[c.id+'/crossover']=[1,2].map(band=>({band,revision:'pass-'+c.id,writable:true,
        values:{frequencyHz:band===1?120:18000,mode:band===1?10:5}}));
      d.usbProcessing[c.id+'/fir-mode']=[{band:0,revision:'mode-'+c.id,writable:true,values:{mode:0}}];
      d.usbProcessing[c.id+'/fir-generator']=[{band:0,revision:'generator-'+c.id,writable:false,
        values:{type:2,window:3,highPassHz:180,lowPassHz:18000,tapIndex:8}}];
    }
  }});
  await ready(page);
  await page.locator('#nav-outputs').click();await page.locator('#nav-crossover').click();
  await page.locator('button[data-channel-tab=Out5]').click();
  const panel=page.locator('#crossover-editor-Out5'), pass=panel.locator('form[data-op=crossover]').first();
  const standby=panel.getByRole('button',{name:'FIR generator',exact:true});
  await standby.click();
  await panel.getByRole('button',{name:'Read FIR generator'}).click();
  await panel.getByText('512',{exact:true}).first().waitFor();
  assert.equal(await panel.locator('form[data-op=fir-mode] select').inputValue(),'iir');
  assert.equal(await pass.isVisible(),true);assert.deepEqual(api.posts(),[]);
  await standby.click();
  await pass.locator('input').first().fill('220');
  const edited=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/usb-processing/out5/crossover'));
  await pass.locator('button[type=submit]').click();
  assert.equal((await (await edited).json()).values.frequencyHz,220);
  // The first edit consumed its control ETag. Reopen the view for a separately reviewed mode edit.
  await page.reload();await ready(page);await page.locator('#nav-outputs').click();
  await page.locator('#nav-crossover').click();await page.locator('button[data-channel-tab=Out5]').click();
  const form=panel.locator('form[data-op=fir-mode]');
  await form.locator('select').selectOption('fir');
  const changed=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/usb-processing/out5/fir-mode'));
  await form.locator('button[type=submit]').click();
  assert.equal((await (await changed).json()).values.mode,1);
  await panel.getByRole('button',{name:'Read FIR generator'}).click();
  await panel.getByText('512',{exact:true}).first().waitFor();
  assert.equal(api.posts().length,2);
});

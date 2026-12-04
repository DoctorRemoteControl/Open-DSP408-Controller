import assert from 'node:assert/strict';
import {test} from 'node:test';
import {fixture} from '../../../../../integration/browser/fixture.mjs';
import {DspSession,HttpApi} from '../../main/resources/web/model.mjs';
const adapter=new URL('../../main/resources/web/console/console-adapter.js',import.meta.url);
const storage=()=>{const items=new Map();return {getItem:k=>items.get(k)??null,setItem:(k,v)=>items.set(k,v),removeItem:k=>items.delete(k)};};
async function setup(t,options={}) {
  const api=await fixture();t.after(()=>api.close());api.registryMode='managed';
  const session=new DspSession(new HttpApi((path,config)=>fetch(api.url+path,config)));
  const {createHost}=await import(adapter);
  const host=createHost({session,storage:storage(),preferences:storage(),...options});
  return {api,host,session};
}
test('registered device selection and fresh meter evidence stay scoped to physical channels',async t=>{
  const {api,host}=await setup(t);
  api.devices.second.firmware='DSP204 V0104';
  api.devices.second.channels=api.devices.second.channels.filter(c=>['ina','inb','out1','out2','out3','out4'].includes(c.id));
  assert.deepEqual((await host.describe()).outputs.at(-1),'Out8');
  const current=await host.request('meters');
  assert.equal(current.channels.at(-1).level_db,-13);
  assert.equal(current.meter_fresh,true);
  await host.connect({transport:'registered',id:'second'});
  assert.deepEqual((await host.describe()).outputs,['Out1','Out2','Out3','Out4']);
  assert.deepEqual(api.posts(),[]);
  api.staleMeters=true;
  const stale=await host.request('meters');
  assert.equal(stale.channels[0].level_db,null);
  assert.equal(stale.meter_fresh,false);
  assert.ok(Date.now()-Date.parse(stale.recorded_at)>2500);
});
test('scalar changes keep verified vs ACK outcomes and reject stale draft revisions',async t=>{
  const preferences=storage(); preferences.setItem('dsp408.verify','on');
  const {api,host}=await setup(t,{preferences});
  await host.describe();
  const status=await host.request('status');
  const result=await host.request('gain',{method:'POST',body:{channel:'Out8',value:'-19.850000000000000001',settings_version:status.settings_version}});
  assert.equal(result.outcome,'verified');
  assert.equal(result.readback.gain_db,-19.9);
  assert.equal(api.posts().at(-1).body.verify,true);
  await new Promise(resolve=>setTimeout(resolve,170));
  const next=await host.request('status');
  api.devices.main.channels.at(-1).gainDb=-10;
  await assert.rejects(host.request('gain',{method:'POST',body:{channel:'Out8',value:'-4',settings_version:next.settings_version}}));
  assert.equal(api.posts().length,1);
  preferences.setItem('dsp408.verify','off');
  const latest=await host.request('status');
  const ack=await host.request('mute',{method:'POST',body:{channel:'Out1',value:'on',settings_version:latest.settings_version}});
  assert.equal(ack.outcome,'acknowledged');
  assert.equal(ack.readback,undefined);
});
test('fader gain requests verify every target even with the ordinary verify preference off',async t=>{
  const {api,host,session}=await setup(t);
  await host.describe();
  session.setStreamStatus('live');
  const setGain=async (channel,value,faderBinding)=>{
    const {settings_version}=await host.request('status');
    return host.request('gain',{method:'POST',faderBinding,body:{channel,value,settings_version,readback:'1'}});
  };
  const first=await setGain('Out1','-8',true);
  assert.equal(first.outcome,'verified');
  assert.equal(first.readback.gain_db,-8);
  const second=await setGain('Out2','-4',true);
  assert.equal(second.outcome,'verified');
  assert.equal(second.readback.gain_db,-4);
  session.setStreamStatus('idle');
  await new Promise(resolve=>setTimeout(resolve,160));
  assert.equal((await setGain('Out1','-9',false)).outcome,'acknowledged');
  assert.deepEqual(api.operations.map(({channelId,verify,ifMatch})=>[channelId,verify,typeof ifMatch]),
    [['out1',true,'string'],['out2',true,'string'],['out1',false,'string']]);
});
test('surface mute requires confirmed readback with ordinary verification off',async t=>{
  const {api,host}=await setup(t);
  const {faderWriteChannels}=await host.describe();
  assert.deepEqual(faderWriteChannels.mute,["InD","Out8"]);
  const {settings_version}=await host.request('status');
  const reply=await host.request('mute',{method:'POST',faderBinding:true,body:{channel:'Out8',value:'on',settings_version}});
  assert.equal(reply.outcome,'verified');
  assert.equal(api.posts().at(-1).body.verify,true);
});
test('a fader gain cannot dispatch without its reviewed revision',async t=>{
  const {api,host}=await setup(t);
  await host.describe();
  await host.request('status');
  await assert.rejects(host.request('gain',{method:'POST',faderBinding:true,body:{channel:'Out1',value:'-8'}}),
    error=>error.httpStatus===409);
  assert.deepEqual(api.posts(),[]);
});
test('a fader gain cannot dispatch on a channel without verified readback',async t=>{
  const {api,host}=await setup(t);
  api.devices.main.gainReadbackUnavailable=true;
  await host.describe();
  const {settings_version}=await host.request('status');
  await assert.rejects(host.request('gain',{method:'POST',faderBinding:true,body:{channel:'Out1',value:'-8',settings_version}}));
  assert.deepEqual(api.posts(),[]);
});
test('a gain revision that changes during fader pacing prevents the next write',async t=>{
  const {api,host}=await setup(t);
  await host.describe();
  const post=async (channel,value)=>{
    const {settings_version}=await host.request('status');
    return {method:'POST',faderBinding:true,body:{channel,value,settings_version}};
  };
  await host.request('gain',await post('Out1','-8'));
  const next=await post('Out2','-4');
  const pending=host.request('gain',next);
  api.devices.main.channels.find(({id})=>id==='out2').gainDb=-12;
  await assert.rejects(pending,error=>error.httpStatus===409);
  assert.deepEqual(api.posts().map(({body})=>body.channelId),['out1']);
});
test('cancelling the fader while waiting for the next gain prevents dispatch',async t=>{
  const {api,host}=await setup(t);
  await host.describe();
  const post=async (channel,value,signal)=>{
    const {settings_version}=await host.request('status');
    return {method:'POST',faderBinding:true,signal,body:{channel,value,settings_version}};
  };
  await host.request('gain',await post('Out1','-8'));
  const abort=new AbortController();
  const pending=host.request('gain',await post('Out2','-4',abort.signal));
  abort.abort();
  await assert.rejects(pending,{name:'AbortError'});
  assert.deepEqual(api.posts().map(({body})=>body.channelId),['out1']);
});
test('monitor can select connected devices and rejects mutations without sending POST',async t=>{
  const {api,host}=await setup(t,{readOnly:true});
  assert.equal((await host.describe()).readOnly,true);
  assert.deepEqual((await host.request('capabilities')).write_channels['--set-gain'],[]);
  await host.connect({transport:'registered',id:'second'});
  await assert.rejects(host.request('gain',{method:'POST',body:{channel:'Out1',value:'-4'}}));
  assert.deepEqual(api.posts(),[]);
});
test('checked link plan persists an interrupted prefix and requires explicit same-target resume',async t=>{
  const {api,host}=await setup(t);
  const main=api.devices.main;
  main.firmware='FIR408 V0115P';main.cache='METER_ONLY';
  main.links=main.channels.map(c=>({channelId:c.id,ownerId:c.id,memberIds:[c.id],storedMask:1}));
  await host.describe();
  const post=(op,body)=>host.request(op,{method:'POST',body});
  const preview=await post('link-edit-preview',{channel:'Out2+Out8',value:'create'});
  assert.deepEqual(preview.members,['Out2','Out8']);
  assert.equal(preview.copies_fir,true);
  main.loseLinkReply='before-headers';
  await assert.rejects(post('link-edit-apply',{value:preview.plan}));
  await host.connect({id:'second',transport:'registered'});
  await assert.rejects(post('link-edit-apply',{value:preview.plan}));
  await host.connect({id:'main',transport:'registered'});
  assert.equal((await host.request('link-edit-capabilities')).saved_plan.plan,preview.plan);
  assert.equal(api.linkAttempts.length,1);
  await post('link-edit-apply',{value:preview.plan});
  assert.equal(api.linkAttempts.length,2);
  assert.notEqual(api.linkAttempts[0].key,api.linkAttempts[1].key);
  assert.equal((await host.request('link-edit-capabilities')).saved_plan,undefined);
});
test('linked EQ, crossovers and matrix changes check the selected native row before writing',async t=>{
  const {api,host}=await setup(t);const d=api.devices.main;
  d.firmware='DSP206 V0104';d.cache='METER_ONLY';d.compactScalars=true;
  d.channels=d.channels.filter(c=>c.id==='ina'||c.id==='inb'||c.id==='out6');
  const out=d.channels.at(-1);Object.assign(out,{compactPeqAvailable:true,compactMatrixAvailable:true,compactDynamicsAvailable:true});
  d.peq={out6:{id:'out6',input:false,compactBandWritable:false,globalBypass:true,
    bands:[{bandIndex:1,frequencyHz:1000,filterType:'Peak',q:1.2,gainDb:-2,bypass:false}]}};
  d.matrix={out6:{id:'out6',routeMask:1,compactWritable:true,routedInputIds:['ina'],
    crosspoints:[{inputId:'ina',gainDb:-2},{inputId:'inb',gainDb:-6}]}};
  d.links=d.channels.map(c=>({channelId:c.id,ownerId:c.id,memberIds:[c.id],storedMask:1}));
  d.crossovers=Object.fromEntries(d.channels.map(c=>[c.id,{lanWriteSupported:true,
    highPass:{frequencyHz:80,slope:'LR -24',bypass:false},lowPass:{frequencyHz:12000,slope:null,bypass:true}}]));
  d.dynamics={out6:{compressor:{thresholdDb:-12,ratioLabel:'1:2.0',attackMs:2,releaseMs:25,kneeDb:1,compactWritable:true},
    limiter:{thresholdDb:-2,attackMs:1,releaseMs:40,kneeDb:0,compactWritable:true}}};
  await host.describe();const post=(op,b)=>host.request(op,{method:'POST',body:{channel:'Out6',...b}});
  assert.equal((await host.request('peq-json',{query:{channel:'Out6'}})).bands[0].type,'peak');
  assert.deepEqual((await host.request('capabilities')).write_channels['--set-peq'],[]);
  await assert.rejects(post('peq',{value:'1',arg1:'1200',arg2:'1',arg3:'0',arg4:'peak',arg5:'off'}));
  assert.equal((await host.request('matrix-json')).outputs[0].inputs[1].enabled,false);
  d.matrix.out6.crosspoints[0].gainDb=-3;
  await assert.rejects(post('route',{value:'InB'}),e=>e.httpStatus===409);
  assert.deepEqual(api.posts(),[]);
  await host.request('matrix-json');
  await post('route',{value:'InB'});assert.deepEqual(d.matrix.out6.routedInputIds,['inb']);
  await host.request('crossovers-json');await post('crossover',{value:'hp',arg1:'90',arg2:'bw12'});
  assert.equal(d.crossovers.out6.highPass.slope,'BW -12');
  assert.equal((await host.request('compressors-json')).outputs[0].ratio,5);
  await post('compressor',{value:'-14',arg1:'6',arg2:'10',arg3:'100',arg4:'3'});
  assert.equal(d.dynamics.out6.compressor.ratioLabel,'1:2.5');
  await host.request('limiters-json');await post('limiter',{value:'-3',arg1:'2',arg2:'120',arg3:'4'});
  assert.equal(d.dynamics.out6.limiter.kneeDb,4);
});
test('matrix routing remains readable independently of the stored gain',async t=>{
  const {api,host}=await setup(t);
  const d=api.devices.main;
  d.firmware='DSP408 V0104';
  const row={id:'out1',routedInputIds:['ina'],routeMask:null,crosspoints:[
    {inputId:'ina',gainDb:null,gainConfirmedFromDevice:false},{inputId:'inb',gainDb:0,gainConfirmedFromDevice:true}]};
  d.matrix={out1:row};
  await host.describe();
  const inputs=async()=>(await host.request('matrix-json',{query:{channel:'Out1'}})).outputs[0].inputs;
  assert.deepEqual(await inputs(),[{channel:'InA',gain_db:null,enabled:true},{channel:'InB',gain_db:0,enabled:false}]);
  row.routedInputIds=[];
  assert.deepEqual((await inputs()).map(p=>p.enabled),[null,null]);
  row.routeMask=0;
  assert.deepEqual((await inputs()).map(p=>p.enabled),[false,false]);
});

test('only classic DSP408 offers and accepts native user slot U20',async t=>{
  const {api,host}=await setup(t);
  const store=()=>host.request('preset-store',{method:'POST',body:{value:'U20',arg1:' Hall'}});
  await host.describe();await host.request('status');
  assert.equal((await host.request('capabilities')).preset_slots.at(-1),'U19');
  await assert.rejects(store());
  api.devices.main.firmware='DSP408 V0104';
  await host.describe();await host.request('status');
  assert.equal((await host.request('capabilities')).preset_slots.at(-1),'U20');
  assert.equal((await store()).outcome,'verified');
  assert.deepEqual(api.posts().at(-1).body,{slot:'U20',name:' Hall'});
});
test('rename and preset use conditional requests and reject wrong or stale slot intent',async t=>{
  const {api,host}=await setup(t);await host.describe();await host.request('status');
  const post=(op,body)=>host.request(op,{method:'POST',body});
  const rename=await post('name',{channel:'Out8',value:'Delay R'});
  assert.equal(rename.readback.name,'Delay R');assert.match(api.posts()[0].ifMatch,/fixture-main-1/);
  await host.request('status');
  await assert.rejects(post('preset-store',{value:'F00',arg1:'wrong'}));
  assert.equal((await post('preset-store',{value:'U09',arg1:'Hall'})).outcome,'verified');
  assert.equal((await host.request('dump')).dspId,'main');
});
test('USB presets use the reviewed directory, last Mini slot and a verified outcome',async t=>{
  const {api,host}=await setup(t), d=api.devices.main;
  d.firmware='4x4MINIPRO V010';d.transport='usb';d.cache='READ_ONLY';
  d.nativePresetDirectory={firmware:d.firmware,active_slot:'U30',active_name:'Hall',
    slots:Array.from({length:30},(_,i)=>({slot:'U'+String(i+1).padStart(2,'0'),
      available:i===29,name:i===29?'Hall':'Default Preset'}))};
  await host.describe();
  assert.equal((await host.request('capabilities')).preset_slots.at(-1),'U30');
  const directory=await host.request('presets-json');
  assert.equal(directory.active_slot,'U30');
  assert.equal(directory.slots.length,30);
  const apply=body=>host.request('preset-recall',{method:'POST',body});
  await assert.rejects(apply({value:'U30',arg1:'Hall'}));
  await assert.rejects(apply({value:'U31',settings_version:directory.settings_version}));
  const reply=await apply({value:'U30',arg1:'Hall',settings_version:directory.settings_version});
  assert.equal(reply.outcome,'verified');
  assert.deepEqual(api.posts().at(-1).body,{slot:'U30',previous_name:'Hall'});
  assert.match(api.posts().at(-1).ifMatch,/fixture-main/);
});
test('tone source uses fresh readback and respects transport-specific editing limits',async t=>{
  const {api,host}=await setup(t);const d=api.devices.main;
  d.firmware='DSP408 V0104';d.testTone={sourceRaw:0,sineSelectorRaw:1,sineFrequenciesHz:[20,25,31.5],writable:true};
  await host.describe();
  const change=body=>host.request('test-tone-sine',{method:'POST',body});
  assert.equal((await change({value:'2'})).readback.sine_frequency_hz,31.5);
  d.testTone.writable=false;await assert.rejects(change({value:'1'}));
  assert.equal(api.posts().length,1);
});

test('direct FIR USB scopes complete EQ and dynamics edits to the reviewed row and native revision',async t=>{
  const {api,host}=await setup(t), d=api.devices.main;
  d.transport='usb';d.firmware='FIR408 V0113P';
  d.links=d.channels.map(c=>({channelId:c.id,ownerId:c.id,memberIds:[c.id],storedMask:1}));
  d.links[1]={channelId:'inb',ownerId:'ina',memberIds:['ina','inb'],storedMask:0};
  d.usbProcessing={
    'out8/limiter':[{band:0,revision:'lim',writable:true,values:{thresholdDb:-5,ratio:15,attackMs:3,releaseMs:100,kneeDb:1}}],
    'ina/input-compressor':[{band:0,revision:'comp',writable:true,values:{thresholdDb:-18,ratio:5,attackMs:3,releaseMs:100,kneeDb:1,frequencyHz:1000,type:2}}],
    'out8/peq':[{band:9,revision:'eq9',writable:true,values:{frequencyHz:1000,gainDb:-2,q:1.3,type:2,bypass:1}}]
  };
  assert.equal((await host.describe()).transport,'usb');
  const caps=await host.request('capabilities');
  assert.ok(caps.write_channels['--set-limiter'].includes('Out8'));
  assert.ok(!caps.write_channels['--set-input-compressor'].includes('InB'));
  const edit=(op,body)=>host.request(op,{method:'POST',body});
  const read=(op,channel)=>host.request(op,{query:{channel}});
  assert.equal((await read('limiters-json','Out8')).outputs[0].ratio,15);
  const lim=await edit('limiter',{channel:'Out8',value:'-6.49999999999999999',arg1:'8',arg2:'10',arg3:'75',arg4:'2'});
  assert.equal(lim.outcome,'verified');
  assert.deepEqual(api.posts().at(-1).body,{band:0,revision:'lim',values:{thresholdDb:-6,ratio:8,attackMs:10,releaseMs:75,kneeDb:2}});
  assert.match(api.posts().at(-1).ifMatch,/^"fixture-main-1\.\d+"$/);
  await read('input-compressors-json','InA');
  await edit('input-compressor',{channel:'InA',value:'-9',arg1:'2',arg2:'4',arg3:'60',arg4:'3',arg5:'800',arg6:'7'});
  assert.equal(api.posts().at(-1).body.values.type,7);assert.equal(api.posts().at(-1).body.values.frequencyHz,800);
  const eq=await read('peq-json','Out8');
  assert.equal(eq.bands[0].type,'high-shelf');
  const body={channel:'Out8',value:'9',arg1:'1200',arg2:'1.2',arg3:'-0.89999999999999999',arg4:'low-shelf',arg5:'off'};
  await assert.rejects(edit('peq',{...body,arg3:'12.000000000000000001'}));
  await edit('peq',body);assert.deepEqual(api.posts().at(-1).body.values,{frequencyHz:1200,q:1.2,gainDb:-0.8,type:1,bypass:0});
  await read('peq-json','Out8'); d.usbProcessing['out8/peq'][0].revision='external-editor';
  await assert.rejects(edit('peq',body),error=>error.httpStatus===409);
});

test('external FIR upload uses reviewed selected-device revision and complete coefficient readback',async t=>{
  const {api,host}=await setup(t);
  const description=await host.describe();
  const caps=await host.request('capabilities');
  assert.deepEqual(caps.fir_import_channels,['InA','InB','Out8']);
  assert.deepEqual(description.readChannels['fir-file-name'],caps.fir_import_channels);
  const version=(await host.request('status')).settings_version;
  const values=Array(512).fill('0');values[255]='.5';values[511]='-0';
  const upload=(channel,settings_version,body=new Blob([values.join(';')]))=>host.request('fir-upload',{
    method:'POST',query:{channel,value:' FIR',settings_version},body});
  await assert.rejects(upload('Out1',version));
  await assert.rejects(upload('Out8','stale'),e=>e.httpStatus===409);
  await assert.rejects(upload('Out8',undefined),e=>e.httpStatus===409);
  await assert.rejects(upload('Out8',version,new Blob(['1,2'])));
  assert.equal(api.posts().length,0);
  const result=await upload('Out8',version);
  assert.equal(result.outcome,'verified');
  const last=api.posts().at(-1);
  assert.equal(last.path,'/api/v1/dsps/main/fir/upload/verified');
  assert.match(last.ifMatch,/^"fixture-main-1\.\d+"$/);
  assert.equal(last.body.coefficients.trim().split('\n').length,512);
  assert.ok(Object.is(Number(last.body.coefficients.trim().split('\n').at(-1)),-0));
  assert.equal(last.body.name,' FIR');
  assert.equal((await host.request('fir-file-name',{query:{channel:'Out8'}})).name,' FIR');
  await assert.rejects(upload('InB',version),e=>e.httpStatus===409);
  api.devices.main.badFirReceipt=true;
  await assert.rejects(upload('InB',(await host.request('status')).settings_version),/readback/i);
});

test('FIR backup is a read-only operation scoped to verified LAN channels',async t=>{
  const {api,host}=await setup(t,{readOnly:true}),d=api.devices.main;
  const coefficients=Array(512).fill(0);coefficients[255]=0.5;
  d.firCoefficients={inb:coefficients};d.firNames={inb:'FIRRGT'};
  const describe=await host.describe();
  assert.deepEqual(describe.readChannels['fir-backup'],['InA','InB','Out8']);
  const read=channel=>host.request('fir-backup',{query:{channel}});
  assert.deepEqual(await read('InB'),{channel:'InB',firmware:'FIR408 V0113P',name:'FIRRGT',coefficients});
  await assert.rejects(read('Out1'),/unavailable/i);
  await assert.rejects(read('InA'),e=>e.httpStatus===409&&e.message.includes('no readable FIR coefficients'));
  assert.deepEqual(api.posts(),[]);
});

test('external FIR import excludes monitoring, USB and unverified firmware',async t=>{
  for(const [transport,firmware,readOnly] of [['tcp','FIR408 V0113P',true],['usb','FIR408 V0113P',false],
      ['tcp','FIR408 V0115P',false],['tcp','DSP408 V0104',false]]) {
    const {api,host}=await setup(t,{readOnly});
    Object.assign(api.devices.main,{transport,firmware});
    const described=await host.describe();
    assert.deepEqual(described.readChannels['fir-backup'],readOnly?['InA','InB','Out8']:[]);
    assert.deepEqual((await host.request('capabilities')).fir_import_channels,[]);
    assert.equal(described.writes.includes('fir-upload'),false);
    await assert.rejects(host.request('fir-upload',{method:'POST',query:{channel:'InA',value:'fir',settings_version:'1'},body:new Blob(['1'])}));
    assert.deepEqual(api.posts(),[]);
  }
});

test('registry overview reads both DSPs and changing selection retires the previous page identity', async t => {
  const {api,host}=await setup(t);
  const main=await host.describe();
  assert.equal(main.deviceId,'main');
  assert.deepEqual((await host.listDevices()).map(({id,connected})=>[id,connected]),[['main',true],['second',true]]);
  const [first,second]=await Promise.all([host.readDeviceMeters('main'),host.readDeviceMeters('second')]);
  assert.ok(first.channels.length>0&&second.channels.length>0);
  assert.equal((await host.describe()).deviceId,'main');
  await host.selectDevice('second');
  assert.equal((await host.describe()).deviceId,'second');
  assert.deepEqual(api.posts(),[]);
  await assert.rejects(host.request('mute',{method:'POST',deviceId:'main',identity:main.identity,
    body:{channel:'Out1',value:'on'}}),{httpStatus:409});
  await host.selectDevice('main');
  await assert.rejects(host.request('mute',{method:'POST',deviceId:'main',identity:main.identity,
    body:{channel:'Out1',value:'on'}}),{httpStatus:409});
  assert.deepEqual(api.posts(),[]);
});

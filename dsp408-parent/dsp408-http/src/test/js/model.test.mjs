import test from 'node:test';
import assert from 'node:assert/strict';
import { DspSession, ApiError, HttpApi, fieldView, globalInputIndicators, meterReading } from '../../main/resources/web/model.mjs';

const clone = value => structuredClone(value);
const channel = {id:'out8',displayName:'Out8',index:11,gainDb:-6,muted:false,phaseInverted:false,delayMs:20,
  gainConfirmedFromDevice:true,muteConfirmedFromDevice:true,phaseConfirmedFromDevice:true,delayConfirmedFromDevice:true};
const capability = name => ({name,valueType:['mute','phase'].includes(name)?'boolean':'number',
  writable:true,readbackSupported:true,minimum:name==='gain'?-60:0,maximum:name==='gain'?12:680,resolution:name==='gain'?[{fromInclusive:-60,toInclusive:-20,step:0.5},{fromInclusive:-20,toInclusive:12,step:0.1}]:[]});
function fixture() {
  const calls=[];
  const api={ async request(path, options={}) {
    calls.push({path,...options});
    if(path==='/api/v1/dsps')return {defaultDsp:'main',dsps:[{id:'main',ip:'127.0.0.1',port:9761}]};
    if(path.endsWith('/control-state'))throw new ApiError('Unsupported',404);
    if(path.endsWith('/capabilities'))return {dspId:'main',connected:true,firmwareRecognized:true,deviceVersion:'FIR408 V0113P',channels:[{id:'out8',parameters:['gain','mute','phase','delay'].map(capability)}]};
    if(path.endsWith('/channels'))return {connected:true,channels:[clone(channel)]};
    if(path.endsWith('/settings-cache'))return {phase:'READY',ready:true,cachedBlockCount:32};
    if(path.endsWith('/refresh'))return {ok:true};
    if(path.endsWith('/parameters/write'))return result(options.body);
    throw new Error('Unexpected path '+path);
  }};
  return {api,calls,session:new DspSession(api)};
}
function result(body, status=body.verify===false?'ACKNOWLEDGED':'VERIFIED') {
  return {requestId:'request-1',dspId:'main',channelId:body.channelId,parameter:body.parameter,
    requestedValue:body.value,normalizedValue:body.value,status,acknowledged:status!=='REJECTED',
    transmitted:status!=='REJECTED',readback:status==='VERIFIED'?{value:body.value,receiveRevision:2,observedAtEpochMs:100,blockIndex:'1C'}:null,
    errorCode:status==='UNCERTAIN'?'readback_mismatch':null};
}
async function ready(f=fixture(), verify=true) { await f.session.loadDevices(); await f.session.pollSnapshot();f.session.setVerification(verify);return f; }
const deferred=()=> {let resolve;const promise=new Promise(r=>{resolve=r;});return {promise,resolve};};

test('page initialization uses cached GETs and never connects, refreshes or writes hardware',async()=>{
 const f=await ready();assert.equal(f.session.connected,true);assert.equal(f.session.channels[0].gainDb,-6);
 assert.ok(f.calls.every(c=>!c.method||c.method==='GET'));
 assert.ok(!f.calls.some(c=>c.path.endsWith('/refresh')));
});
test('verified write preflights the displayed baseline and marks full snapshot stale',async()=>{
 const f=await ready();const r=await f.session.write('out8','gain',-12,-6);
 assert.equal(r.status,'VERIFIED');assert.equal(f.session.cache.phase,'STALE');
 assert.equal(f.session.channels[0].gainDb,-12);assert.equal(f.session.channels[0].gainConfirmedFromDevice,true);
 assert.deepEqual(f.calls.at(-1).body,{channelId:'out8',parameter:'gain',value:-12,verify:true});
});
test('USB requires verification even with the optional setting disabled',async()=>{
 const f=fixture(),request=f.api.request;
 f.api.request=(path,options)=>path==='/api/v1/dsps'
   ?Promise.resolve({dsps:[{id:'main',transport:'usb'}]}):request(path,options);
 await ready(f,false);
 const result=await f.session.write('out8','gain',-12,-6);
 assert.equal(result.status,'VERIFIED');
 assert.equal(f.calls.at(-1).body.verify,true);
});

test('compact LAN advertises only scoped verified scalar operations',async()=>{
 const f=fixture(),original=f.api.request;
 f.api.request=async(path,options)=>{
  const data=await original(path,options);
  if(path.endsWith('/capabilities'))return {...data,deviceVersion:'DSP206 V0104P',firmwareRecognized:false,
    channels:[{id:'out6',parameters:['gain','mute','delay','phase'].map(capability)}]};
  if(path.endsWith('/channels'))return {...data,channels:[{...channel,id:'out6',index:9}]};
  if(path.endsWith('/settings-cache'))return {phase:'METER_ONLY',ready:false};
  return data;
 };
 await ready(f,false);
 assert.equal(f.session.canControl('out6','phase'),false);
 assert.equal(f.session.canControl('out6','gain'),true);
 assert.equal(f.session.canControl('out6','delay'),true);
 assert.equal(f.session.canControl('out6','mute'),true);
 const response=await f.session.write('out6','gain',-3,-6);
 assert.equal(response.status,'VERIFIED');
 assert.equal(f.session.cache.phase,'METER_ONLY');
 assert.deepEqual(f.calls.at(-1).body,{channelId:'out6',parameter:'gain',value:-3,verify:true});
});

test('managed USB registration leaves an empty selector out of the request and does not connect',async()=>{
 const f=fixture(),request=f.api.request;
 let registration;
 f.api.request=async(path,options={})=>{
  if(path==='/api/v1/devices'){
   if(options.method==='POST'){
    registration=options.body;f.calls.push({path,...options});
    return {created:true,device:{...registration,id:'rack-usb'}};
   }
   return {mode:'managed'};
  }
  if(path==='/api/v1/dsps'&&registration)return {dsps:[{id:'rack-usb',transport:'usb'}]};
  return request(path,options);
 };
 await f.session.loadRegistry();
 await f.session.registerUsb('Rack-Usb','  ');
 assert.equal(f.session.deviceId,'rack-usb');
 assert.deepEqual(f.calls.filter(c=>c.method==='POST').map(c=>c.body),
   [{id:'Rack-Usb',transport:'usb',autoConnect:false}]);
});
test('unknown firmware, offline, unknown values and unsupported parameters cannot transmit',async()=>{
 for(const change of [s=>s.capabilities.firmwareRecognized=false,s=>s.connected=false,s=>s.channels[0].gainDb=null,s=>s.capabilities.channels[0].parameters[0].writable=false]) {
  const f=await ready();change(f.session);await assert.rejects(f.session.write('out8','gain',-12,-6));
  assert.equal(f.calls.filter(c=>c.method==='POST').length,0);
 }
});
test('blank, nonfinite, boolean-as-number and out-of-range values reject before requests',async()=>{
 for(const value of ['',null,true,NaN,Infinity,13,-61]) {
  const f=await ready();const count=f.calls.length;await assert.rejects(f.session.write('out8','gain',value,-6));assert.equal(f.calls.length,count);
 }
});
test('optional strict verification disables unsupported readback; normal ACK controls stay unconfirmed',async()=>{
 const f=await ready();f.session.capabilities.channels[0].parameters.find(p=>p.name==='mute').readbackSupported=false;
 await assert.rejects(f.session.write('out8','mute',true,false));
 const original=f.api.request;f.api.request=async(p,o)=>p.endsWith('/parameters/write')?result(o.body,'ACKNOWLEDGED'):original(p,o);
 f.session.setVerification(false);const r=await f.session.write('out8','mute',true,false);
 assert.equal(r.status,'ACKNOWLEDGED');assert.equal(f.session.channels[0].muted,true);assert.equal(f.session.channels[0].muteConfirmedFromDevice,false);
});
test('concurrent edit is visible and does not issue a POST',async()=>{
 const f=await ready();const original=f.api.request;
 f.api.request=async(p,o)=>p.endsWith('/channels')?{connected:true,channels:[{...channel,gainDb:-3}]}:original(p,o);
 await assert.rejects(f.session.write('out8','gain',-12,-6),/changed elsewhere/i);
 assert.equal(f.session.channels[0].gainDb,-3);assert.equal(f.calls.filter(c=>c.method==='POST').length,0);
});
test('a lost POST reply is uncertain, is not retried, and blocks further writes until explicit full refresh',async()=>{
 const f=await ready();const original=f.api.request;let posts=0;
 f.api.request=async(p,o)=> {if(p.endsWith('/parameters/write')){posts++;throw new ApiError('Connection lost',0,null);}return original(p,o);};
 await assert.rejects(f.session.write('out8','gain',-12,-6));assert.equal(f.session.uncertain,true);
 await assert.rejects(f.session.write('out8','gain',-10,-6));assert.equal(posts,1);
 await f.session.pollSnapshot();assert.equal(f.session.uncertain,true);
 await f.session.refreshDevice();assert.equal(f.session.uncertain,false);
});
test('structured UNCERTAIN on an HTTP error preserves readback and blocks more writes',async()=>{
 const f=await ready();const original=f.api.request;
 f.api.request=async(p,o)=> {if(p.endsWith('/parameters/write'))throw new ApiError('Mismatch',409,result(o.body,'UNCERTAIN'));return original(p,o);};
 const r=await f.session.write('out8','gain',-12,-6);assert.equal(r.status,'UNCERTAIN');assert.equal(f.session.uncertain,true);
});
test('definite REJECTED overload preserves old value and is not uncertain',async()=>{
 const f=await ready();const original=f.api.request;
 f.api.request=async(p,o)=> {if(p.endsWith('/parameters/write'))throw new ApiError('Full',503,result(o.body,'REJECTED'));return original(p,o);};
 const r=await f.session.write('out8','gain',-12,-6);assert.equal(r.status,'REJECTED');assert.equal(f.session.channels[0].gainDb,-6);assert.equal(f.session.uncertain,false);
});
test('only one browser write is admitted and an in-flight old-device outcome cannot touch a new device',async()=>{
 const f=await ready();const hold=deferred();const original=f.api.request;
 f.api.request=async(p,o)=>p.endsWith('/parameters/write')?hold.promise:original(p,o);
 const writing=f.session.write('out8','gain',-12,-6);await new Promise(r=>setImmediate(r));
 await assert.rejects(f.session.write('out8','gain',-10,-6),/progress|busy/i);
 f.session.setVerification(false);f.session.selectDevice('second');assert.equal(f.session.verifyChanges,false);
 hold.resolve(result({channelId:'out8',parameter:'gain',value:-12}));await writing;
 assert.equal(f.session.deviceId,'second');assert.equal(f.session.channels.length,0);assert.equal(f.session.lastResult,null);
});
test('delayed old-device GET is ignored and snapshot polls never overlap for one generation',async()=>{
 const f=await ready();const hold=deferred();const original=f.api.request;let reads=0;
 f.api.request=async(p,o)=> {if(p.endsWith('/channels')){reads++;return hold.promise;}return original(p,o);};
 const a=f.session.pollSnapshot();const b=f.session.pollSnapshot();assert.equal(reads,1);
 f.session.selectDevice('second');hold.resolve({connected:true,channels:[channel]});await Promise.all([a,b]);
 assert.equal(f.session.channels.length,0);assert.equal(f.session.deviceId,'second');
});
test('malformed success and a result for another device must never be displayed as success',async()=>{
 for(const bad of [{status:'VERIFIED'},{...result({channelId:'out8',parameter:'gain',value:-12}),dspId:'other'}]) {
  const f=await ready();const original=f.api.request;
  f.api.request=async(p,o)=>p.endsWith('/parameters/write')?bad:original(p,o);
  await assert.rejects(f.session.write('out8','gain',-12,-6));assert.equal(f.session.uncertain,true);
 }
});
test('a successful refresh response without a READY snapshot does not clear uncertainty',async()=>{
 const f=await ready();f.session.uncertain=true;const original=f.api.request;
 f.api.request=async(p,o)=>p.endsWith('/settings-cache')?{phase:'STALE',ready:false}:original(p,o);
 await assert.rejects(f.session.refreshDevice());assert.equal(f.session.uncertain,true);
});
test('unknown fields and stale/unmapped meters render as unknown rather than zero or live',()=>{
 assert.equal(fieldView({...channel,gainDb:null},'gain').value,null);
 const envelope={connected:true,meters:{observedAtEpochMs:1000,rawPayloadConfirmedFromDevice:true,channels:[{id:'out8',levelDb:-12,levelConfirmedFromDevice:true,channelMappingConfirmed:true,levelCalibrationConfirmed:true}]}};
 assert.equal(meterReading(envelope,'out8',1500).value,-12);assert.equal(meterReading(envelope,'out8',6000).fresh,false);
 envelope.meters.channels[0].channelMappingConfirmed=false;assert.equal(meterReading(envelope,'out8',1500).value,null);
});
test('FIR editor mapping shows the editor level without asserting physical mapping',()=>{
 const output={id:'out8',levelDb:4,editorLevelDb:-12,levelConfirmedFromDevice:true,
  channelMappingConfirmed:false,editorChannelMappingConfirmed:true,levelCalibrationConfirmed:true};
 const envelope={connected:true,deviceVersion:'FIR408 V0113P',
  meters:{observedAtEpochMs:1000,rawPayloadConfirmedFromDevice:true,channels:[output]}};
 const reading=meterReading(envelope,'out8',1500);
 assert.equal(reading.value,-12);
 assert.equal(reading.editorScale,true);
 assert.equal(reading.fresh,true);
 assert.equal(meterReading(envelope,'out8',4000).fresh,false);
 output.editorChannelMappingConfirmed=false;
 assert.equal(meterReading(envelope,'out8',1500).value,null);
 output.editorChannelMappingConfirmed=true;
 output.editorLevelDb=null;
 assert.equal(meterReading(envelope,'out8',1500).value,null);
});
test('V0104 shows firmware-derived clip and panel LIMIT on the editor scale',()=>{
 const output={id:'out8',levelDb:-31.875,levelConfirmedFromDevice:true,channelMappingConfirmed:true,
  levelCalibrationConfirmed:false,limiterActive:true,limiterConfirmedFromDevice:true,limiterMappingConfirmed:true,
  clipActive:true,
  outputDynamics:{compressorIndicatorActive:true,limiterIndicatorActive:false,overviewIndicatorActive:true}};
 const envelope={connected:true,deviceVersion:'DSP408 V0104',meters:{observedAtEpochMs:1000,rawPayloadConfirmedFromDevice:true,channels:[output]}};
 let reading=meterReading(envelope,'out8',1500);
 assert.equal(reading.value,-31.875);assert.equal(reading.editorScale,true);assert.equal(reading.fresh,true);
 assert.equal(reading.clip,true);assert.equal(reading.compressing,true);assert.equal(reading.limiting,false);
 assert.equal(reading.panelLimit,true);
 const pEnvelope={...envelope,deviceVersion:'DSP408 V0104P'};
 assert.equal(meterReading(pEnvelope,'out8',1500).value,null);
 output.editorLevelDb=-31.875;
 const pReading=meterReading(pEnvelope,'out8',1500);
 assert.equal(pReading.clip,true);assert.equal(pReading.panelLimit,true);
 output.clipActive=null;
 output.outputDynamics.overviewIndicatorActive=null;
 reading=meterReading(envelope,'out8',1500);
 assert.equal(reading.clip,null);
 assert.equal(reading.panelLimit,null);
 output.levelDb=null;output.levelConfirmedFromDevice=false;output.outputDynamics.limiterIndicatorActive=true;
 reading=meterReading(envelope,'out8',1500);
 assert.equal(reading.value,null);assert.equal(reading.compressing,true);assert.equal(reading.limiting,true);
 assert.equal(meterReading(envelope,'out8',4000).limiting,false);
 assert.equal(meterReading(envelope,'out8',4000).panelLimit,null);
 envelope.meters.rawPayloadConfirmedFromDevice=false;
 assert.equal(meterReading(envelope,'out8',1500).compressing,false);
});

test('compact V0104 profiles show the combined LIMIT and preserve unknown CLIP',()=>{
 const output={id:'out1',levelDb:3,editorLevelDb:3,levelConfirmedFromDevice:true,channelMappingConfirmed:true,
  levelCalibrationConfirmed:false,limiterActive:true,limiterConfirmedFromDevice:true,limiterMappingConfirmed:true,
  clipActive:null,outputDynamics:{compressorIndicatorActive:false,limiterIndicatorActive:false,overviewIndicatorActive:false}};
 const meters={observedAtEpochMs:1000,rawPayloadConfirmedFromDevice:true,channels:[output]};
 for(const deviceVersion of ['DSP204 V0104','DSP204 V0104P','DSP206 V0104','DSP206 V0104P']) {
  const envelope={connected:true,deviceVersion,meters};
  output.outputDynamics.overviewIndicatorActive=false;
  assert.equal(meterReading(envelope,'out1',1500).clip,null);
  assert.equal(meterReading(envelope,'out1',1500).panelLimit,false);
  output.outputDynamics.overviewIndicatorActive=true;
  assert.equal(meterReading(envelope,'out1',1500).panelLimit,true);
  output.outputDynamics.overviewIndicatorActive=null;
  assert.equal(meterReading(envelope,'out1',1500).panelLimit,null);
 }
 assert.equal(meterReading({connected:true,deviceVersion:'DSP206 V0104PX',meters},'out1',1500).panelLimit,undefined);
});

test('the existing FIR limiter flag remains visible on a confirmed sample',()=>{
 const output={id:'out1',levelDb:-12,levelConfirmedFromDevice:true,channelMappingConfirmed:true,
  levelCalibrationConfirmed:true,limiterActive:true,limiterConfirmedFromDevice:true,limiterMappingConfirmed:true};
 const envelope={connected:true,deviceVersion:'FIR408 V0113P',meters:{observedAtEpochMs:1000,rawPayloadConfirmedFromDevice:true,channels:[output]}};
 const reading=meterReading(envelope,'out1',1500);
 assert.equal(reading.value,-12);assert.equal(reading.editorScale,false);assert.equal(reading.limiting,true);
});

test('confirmed Mini input indicators are device-wide and expire with the sample',()=>{
 const input={id:'ina',levelDb:-12,editorLevelDb:-12,levelConfirmedFromDevice:true,channelMappingConfirmed:true};
 const envelope={connected:true,deviceVersion:'4x4MINI V010',meters:{observedAtEpochMs:1000,
  rawPayloadConfirmedFromDevice:true,globalInputSignal:true,globalInputClip:false,channels:[input]}};
 assert.deepEqual(globalInputIndicators(envelope,1500),{signal:true,clip:false});
 assert.equal(meterReading(envelope,'ina',1500).value,-12);
 assert.equal(meterReading(envelope,'ina',1500).clip,false);
 assert.equal(globalInputIndicators(envelope,4000),null);
 assert.equal(globalInputIndicators({...envelope,connected:false},1500),null);
});

test('a read-only settings session exposes only output crossover readback',()=>{
 const {session}=fixture();
 session.cache={phase:'READ_ONLY'};
 session.channels=[{id:'ina',index:0},{id:'out1',index:4}];
 assert.equal(session.canReadCrossover('out1'),true);
 assert.equal(session.canReadCrossover('ina'),false);
 assert.equal(session.canReadCrossover('out5'),false);
 assert.equal(session.classicCrossoverEditsSupported,false);
 assert.equal(session.linkReadSupported,false);
});

test('a new read-only configuration generation supersedes opened setting panels',async()=>{
 const {session}=await ready();
 session.cache={phase:'READ_ONLY',generation:1};
 const before=session.settingsContext;
 assert.notEqual(before,null);
 session.cache={phase:'READ_ONLY',generation:2};
 assert.notEqual(session.settingsContext,before);
});

test('FIR408 V0115P displays the editor level, derived clip and independent limiter flag',()=>{
 const output={id:'out8',levelDb:3.001,editorLevelDb:3.001,levelConfirmedFromDevice:true,channelMappingConfirmed:true,
  levelCalibrationConfirmed:false,clipActive:true,limiterActive:true,limiterConfirmedFromDevice:true,
  limiterMappingConfirmed:true};
 const envelope={connected:true,deviceVersion:'FIR408 V0115P',meters:{observedAtEpochMs:1000,rawPayloadConfirmedFromDevice:true,channels:[output]}};
 const reading=meterReading(envelope,'out8',1500);
 assert.equal(reading.value,3.001);assert.equal(reading.editorScale,true);assert.equal(reading.fresh,true);
 assert.equal(reading.clip,true);assert.equal(reading.limiting,true);
 output.clipActive=null;
 assert.equal(meterReading(envelope,'out8',1500).clip,false);
 output.editorLevelDb=null;
 assert.equal(meterReading({...envelope,deviceVersion:'FIR408 V0115'},'out8',1500).value,null);
});

test('FIR408 V0113P prefers the native editor reading to its calibrated level',()=>{
 const input={id:'ina',levelDb:36.99,editorLevelDb:-3.000175,levelConfirmedFromDevice:true,
  channelMappingConfirmed:true,levelCalibrationConfirmed:true,clipActive:true};
 const envelope={connected:true,deviceVersion:'FIR408 V0113P',meters:{observedAtEpochMs:1000,rawPayloadConfirmedFromDevice:true,channels:[input]}};
 const reading=meterReading(envelope,'ina',1500);
 assert.equal(reading.value,-3.000175);assert.equal(reading.editorScale,true);assert.equal(reading.clip,true);
 input.editorLevelDb=null;
 assert.equal(meterReading(envelope,'ina',1500).value,36.99);
 assert.equal(meterReading(envelope,'ina',1500).editorScale,false);
});

test('HTTP transport uses same-origin JSON, no-store reads and retains error outcome bodies',async()=>{
 let captured;const api=new HttpApi(async(p,o)=>{captured=o;return {ok:false,status:503,json:async()=>({status:'REJECTED',errorCode:'dsp_overloaded'})};});
 await assert.rejects(api.request('/api/v1/dsps/main/parameters/write',{method:'POST',body:{value:-6}}),e=>e instanceof ApiError&&e.status===503&&e.body.status==='REJECTED');
 assert.equal(captured.credentials,'same-origin');assert.equal(captured.headers['Content-Type'],'application/json');assert.equal(captured.cache,'no-store');
});

test('an old in-flight snapshot cannot overwrite a later verified write',async()=>{
 const f=await ready();const hold=deferred();const original=f.api.request;let first=true;
 f.api.request=async(p,o)=>{if(p.endsWith('/channels')&&first){first=false;return hold.promise;}return original(p,o);};
 const poll=f.session.pollSnapshot();await f.session.write('out8','gain',-12,-6);
 hold.resolve({connected:true,channels:[clone(channel)]});await poll;
 assert.equal(f.session.channels[0].gainDb,-12);assert.equal(f.session.cache.phase,'STALE');
});
test('uncertainty belongs to its device and cannot be cleared by switching away and back',async()=>{
 const f=await ready();const hold=deferred();const original=f.api.request;
 f.api.request=async(p,o)=>p.endsWith('/parameters/write')?hold.promise:original(p,o);
 const writing=f.session.write('out8','gain',-12,-6);await new Promise(r=>setImmediate(r));
 f.session.selectDevice('second');hold.resolve(result({channelId:'out8',parameter:'gain',value:-12},'UNCERTAIN'));await writing;
 assert.equal(f.session.uncertain,false);f.session.selectDevice('main');assert.equal(f.session.uncertain,true);
});
test('an ACK-only response cannot fulfill a request which required verification',async()=>{
 const f=await ready();const original=f.api.request;
 f.api.request=async(p,o)=>p.endsWith('/parameters/write')?result(o.body,'ACKNOWLEDGED'):original(p,o);
 await assert.rejects(f.session.write('out8','gain',-12,-6));assert.equal(f.session.uncertain,true);
});

test('normal controls wait for ACK only, never read back or force a full refresh',async()=>{
 const f=await ready(fixture(),false);assert.equal(f.session.verifyChanges,false);
 const r=await f.session.write('out8','gain',-12,-6);assert.equal(r.status,'ACKNOWLEDGED');
 assert.equal(f.calls.at(-1).body.verify,false);assert.equal(f.session.channels[0].gainConfirmedFromDevice,false);
 assert.equal(f.calls.filter(c=>c.method==='POST').length,1);assert.equal(f.session.cache.phase,'STALE');
});
test('unknown mute state allows an explicit set-mute command, never an implicit unmute',async()=>{
 const f=await ready(fixture(),false);f.session.channels[0].muted=null;
 const original=f.api.request;f.api.request=async(p,o)=>p.endsWith('/channels')?{connected:true,channels:[{...channel,muted:null}]}:original(p,o);
 await assert.rejects(f.session.write('out8','mute',false,null));
 const r=await f.session.write('out8','mute',true,null);assert.equal(r.status,'ACKNOWLEDGED');
 assert.equal(f.session.channels[0].muteConfirmedFromDevice,false);
});

test('interactive writes have one stable request key and bounded browser waits',async()=>{
 const f=await ready(fixture(),false);await f.session.write('out8','gain',-12,-6);
 const post=f.calls.at(-1);assert.equal(post.preferImmediate,true);assert.match(post.requestKey,/^[0-9a-f]{32}$/);assert.equal(post.timeout,2000);
});
test('transport separates backend duration from the total browser roundtrip',async()=>{
 let now=0,captured;
 const api=new HttpApi(async(p,o)=>{captured=o;now=280;return {ok:true,status:200,headers:{get:()=> 'backend;dur=60.000'},json:async()=>({status:'ACKNOWLEDGED'})};},()=>now);
 await api.request('/api/v1/dsps/main/parameters/write',{method:'POST',body:{value:-6},requestKey:'a'.repeat(32),preferImmediate:true});
 assert.equal(captured.headers['Idempotency-Key'],'a'.repeat(32));assert.equal(captured.headers.Prefer,'wait=0');
 assert.equal(api.lastWriteTiming.totalMs,280);assert.equal(api.lastWriteTiming.backendMs,60);assert.equal(api.lastWriteTiming.outsideBackendMs,220);
});

test('restarting visibility polling coalesces the initial device-list request',async()=>{
 const f=fixture(),hold=deferred();const original=f.api.request;let count=0;
 f.api.request=async(p,o)=>{if(p==='/api/v1/dsps'){count++;return hold.promise;}return original(p,o);};
 const pending=Array.from({length:10},()=>f.session.loadDevices());assert.equal(count,1);
 hold.resolve({defaultDsp:'main',dsps:[{id:'main'}]});await Promise.all(pending);assert.equal(f.session.generation,1);
});

test('control feedback timing includes cached preflight and resets on device switch',async()=>{
 const f=await ready(fixture(),false);let now=0;f.api.clock=()=>now;const original=f.api.request;
 f.api.request=async(path,options)=>{
  if(path.endsWith('/channels'))now+=250;
  if(path.endsWith('/parameters/write')){now+=80;f.api.lastWriteTiming={requestKey:options.requestKey,backendMs:60};}
  return original(path,options);
 };
 await f.session.write('out8','gain',-12,-6);
 assert.equal(f.session.lastInteractionTiming.totalMs,330);assert.equal(f.session.lastInteractionTiming.backendMs,60);
 f.session.selectDevice('second');assert.equal(f.session.lastInteractionTiming,null);
});

test('an old explicit refresh cannot clear uncertainty after automatic device-list selection',async()=>{
 const f=await ready(fixture(),false),hold=deferred(),entered=deferred();const original=f.api.request;
 let members=['main','second'],slow=false;
 f.api.request=async(path,options)=>{
  if(path==='/api/v1/dsps')return {defaultDsp:members[0],dsps:members.map(id=>({id}))};
  const device=path.split('/')[4];
  if(path.endsWith('/capabilities'))return {...await original(path,options),dspId:device};
  if(device==='second'&&path.endsWith('/parameters/write'))return {...result(options.body,'UNCERTAIN'),dspId:'second'};
  if(device==='main'&&path.endsWith('/refresh'))slow=true;
  if(device==='main'&&path.endsWith('/channels')&&slow){entered.resolve();return hold.promise;}
  return original(path,options);
 };
 await f.session.loadDevices();f.session.selectDevice('second');await f.session.pollSnapshot();
 await f.session.write('out8','gain',-12,-6);assert.equal(f.session.uncertain,true);
 f.session.selectDevice('main');await f.session.pollSnapshot();const refreshing=f.session.refreshDevice();await entered.promise;
 members=['second'];await f.session.loadDevices();await f.session.pollSnapshot();assert.equal(f.session.uncertain,true);
 hold.resolve({connected:true,channels:[clone(channel)]});await refreshing;
 assert.equal(f.session.deviceId,'second');assert.equal(f.session.uncertain,true);assert.equal(f.session.canControl('out8','gain'),false);
 assert.notEqual(f.session.notice?.message,'Full device snapshot refreshed.');
});

test('gain resolution follows capability bands across a shared boundary',async()=>{
 const {gainValueAt,nextGainValue}=await import('../../main/resources/web/model.mjs');
 const cap={minimum:-60,maximum:12,resolution:[{fromInclusive:-60,toInclusive:-20,step:0.5},{fromInclusive:-20,toInclusive:12,step:0.1}]};
 assert.equal(gainValueAt(-19.85,cap),-19.8);assert.equal(gainValueAt(-15.950000000000001,cap),-16);
 assert.equal(gainValueAt(-24.9,cap),-25);assert.equal(gainValueAt(-12.34,cap),-12.3);
 assert.equal(nextGainValue(-20.5,1,cap),-20);assert.equal(nextGainValue(-20,1,cap),-19.9);
 assert.equal(nextGainValue(-19.9,-1,cap),-20);assert.equal(nextGainValue(-20,-1,cap),-20.5);
 assert.equal(nextGainValue(-60,-1,cap),-60);assert.equal(nextGainValue(12,1,cap),12);
});

function liveFixture() {
 const f=fixture();const original=f.api.request;
 f.state={dspId:'main',instanceId:'runtime-a',revision:4,connected:true,channels:[clone(channel)],capabilities:{dspId:'main',connected:true,firmwareRecognized:true,channels:[{id:'out8',parameters:['gain','mute','phase','delay'].map(capability)}]},settingsCache:{phase:'READY',ready:true}};
 f.api.request=async(path,options={})=>{
  if(path.endsWith('/control-state')){f.calls.push({path,...options});return clone(f.state);}
  return original(path,options);
 };return f;
}
test('control snapshots reject older revisions and retired incarnations',async()=>{
 const f=await ready(liveFixture(),false);
 assert.equal(f.session.instanceId,'runtime-a');assert.equal(f.session.revision,4);
 f.session.receiveState({...clone(f.state),revision:8,channels:[{...channel,gainDb:-8}]});
 f.session.receiveState({...clone(f.state),revision:5,channels:[{...channel,gainDb:-5}]});
 assert.equal(f.session.channel('out8').gainDb,-8);
 const generation=f.session.generation;
 f.session.receiveState({...clone(f.state),instanceId:'runtime-b',revision:0,channels:[{...channel,gainDb:-2}]});
 assert.ok(f.session.generation>generation);assert.equal(f.session.channel('out8').gainDb,-2);
 f.session.receiveState({...clone(f.state),revision:99});assert.equal(f.session.instanceId,'runtime-b');
});
test('conditional write binds fresh cached state and 412 is a definite unsent conflict',async()=>{
 const f=await ready(liveFixture(),false),original=f.api.request;
 f.api.request=async(p,o)=>{
  if(p.endsWith('/parameters/write')){f.calls.push({path:p,...o});throw new ApiError('Changed elsewhere',412,{error:'conflict',errorCode:'revision_conflict',transmitted:false,current:{...clone(f.state),revision:5,channels:[{...channel,gainDb:-3}]}});}
  return original(p,o);
 };
 await assert.rejects(f.session.write('out8','gain',-12,-6),/changed elsewhere/i);
 assert.equal(f.calls.at(-1).expectedEtag,'"runtime-a.4"');assert.equal(f.session.uncertain,false);
 assert.equal(f.session.channel('out8').gainDb,-3);assert.equal(f.session.conflict.parameter,'gain');
});
test('a newer pushed state wins over a late ACK and a stale preflight cannot transmit',async()=>{
 const f=await ready(liveFixture(),false),original=f.api.request,hold=deferred();
 f.api.request=async(p,o)=>p.endsWith('/parameters/write')?hold.promise:original(p,o);
 const writing=f.session.write('out8','gain',-12,-6);await new Promise(r=>setImmediate(r));
 f.session.receiveState({...clone(f.state),revision:6,channels:[{...channel,gainDb:-2}]});
 hold.resolve(result({channelId:'out8',parameter:'gain',value:-12,verify:false}));await writing;
 assert.equal(f.session.channel('out8').gainDb,-2);
 await new Promise(r=>setTimeout(r,170));
 await assert.rejects(f.session.write('out8','gain',-8,-2),/newer|changed|current/i);
});
test('same-ID replacement during preflight invalidates the command binding',async()=>{
 const f=await ready(liveFixture(),false),original=f.api.request;
 f.api.request=async(p,o)=>p.endsWith('/control-state')?{...clone(f.state),instanceId:'runtime-b',revision:0}:original(p,o);
 assert.equal(await f.session.write('out8','gain',-12,-6),null);
 assert.equal(f.calls.filter(c=>c.method==='POST').length,0);assert.equal(f.session.instanceId,'runtime-b');
});
test('obsolete unsupported preflight cannot downgrade the current processor to unconditional writes',async()=>{
 for(const status of [404,405,501])for(const nextId of ['second','main']) {
  const f=await ready(liveFixture(),false),original=f.api.request,hold=deferred();let oldPreflight=true;
  f.api.request=async(p,o={})=>{
   if(p.endsWith('/control-state')&&oldPreflight){oldPreflight=false;await hold.promise;throw new ApiError('Old processor unavailable',status);}
   if(p.endsWith('/parameters/write')){f.calls.push({path:p,...o});return {...result(o.body),dspId:nextId};}
   return original(p,o);
  };
  const oldWrite=f.session.write('out8','gain',-12,-6);
  f.session.receiveDevices({defaultDsp:nextId,dsps:[{id:nextId}]});
  f.state={...clone(f.state),dspId:nextId,instanceId:'runtime-b',revision:7,
   capabilities:{...clone(f.state.capabilities),dspId:nextId}};
  f.session.receiveState(clone(f.state));
  hold.resolve();assert.equal(await oldWrite,null);
  await f.session.write('out8','gain',-8,-6);
  const posted=f.calls.find(c=>c.method==='POST');
  assert.equal(posted.path,`/api/v1/dsps/${nextId}/parameters/write`);
  assert.equal(posted.expectedEtag,'"runtime-b.7"');
  assert.equal(f.session.controlStateSupported,true);
 }
});
test('short outgoing rate limit refuses extra writes without a deferred queue',async()=>{
 const f=await ready(liveFixture(),false);await f.session.write('out8','gain',-12,-6);
 await assert.rejects(f.session.write('out8','gain',-10,-12),/busy|wait|progress/i);
 await new Promise(r=>setTimeout(r,180));assert.equal(f.calls.filter(c=>c.method==='POST').length,1);
});

test('preflight cannot send after stream loss or freshly revoked firmware capability',async()=>{
 for(const revoke of [f=>f.session.setStreamStatus('reconnecting'),f=>{f.state.capabilities.firmwareRecognized=false;}]) {
  const f=await ready(liveFixture(),false),original=f.api.request,hold=deferred();
  f.api.request=async(p,o)=>p.endsWith('/control-state')?hold.promise:original(p,o);
  const writing=f.session.write('out8','gain',-12,-6);revoke(f);hold.resolve(clone(f.state));
  await assert.rejects(writing,/unavailable|paused|firmware|capabilit/i);
  assert.equal(f.calls.filter(c=>c.method==='POST').length,0);
 }
});
test('HTTP transport passes the exact strong conditional tag unchanged',async()=>{
 let options;const api=new HttpApi(async(p,o)=>{options=o;return {ok:true,status:200,json:async()=>({})};});
 await api.request('/parameters/write',{method:'POST',body:{},expectedEtag:'"runtime-a.4"'});
 assert.equal(options.headers['If-Match'],'"runtime-a.4"');
});

test('an older crossover read cannot repopulate the cache after a newer failure',async()=>{
 const {session,api}=await ready(),hold=deferred();
 api.request=()=>hold.promise;
 const older=session.readCrossover('out8');
 api.request=async()=>{throw new Error('Crossover readback failed');};
 await assert.rejects(session.readCrossover('out8'),/readback failed/);
 hold.resolve({highPass:{frequencyHz:32},lowPass:{frequencyHz:300}});
 await assert.rejects(older,/superseded/);
 assert.equal(session.crossoverRecords.has('out8'),false);
});

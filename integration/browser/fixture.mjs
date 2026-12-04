import http from 'node:http';
import {gainValueAt} from '../../dsp408-parent/dsp408-http/src/main/resources/web/model.mjs';
import {readFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
const root=new URL('../../dsp408-parent/dsp408-http/src/main/resources/web/',import.meta.url);
const mime={'.html':'text/html','.mjs':'text/javascript','.css':'text/css','.svg':'image/svg+xml'};
const fields={gain:'gainDb',mute:'muted',phase:'phaseInverted',delay:'delayMs'};
const confirmed={gain:'gainConfirmedFromDevice',mute:'muteConfirmedFromDevice',phase:'phaseConfirmedFromDevice',delay:'delayConfirmedFromDevice'};
const names=['InA','InB','InC','InD','Out1','Out2','Out3','Out4','Out5','Out6','Out7','Out8'];

/** Controlled HTTP API fixture, never a DSP emulator or hardware reference. */
export async function fixture() {
 const delivered=new Map(),linkDeliveries=new Map();
 const state={operations:[],linkAttempts:[],linkJitter:[],linkIndex:0,replyDelayMs:0,channelDelayMs:0,backendDelayMs:0,requests:[],writeMode:'verified',staleMeters:false,unknownFirmware:false,failReads:false,devices:{},streams:new Set(),sseUnsupported:false,controlStateUnsupported:false,suppressEvents:false,registryMode:'static'};
 const newDevice=(id,connected)=>({instanceId:`fixture-${id}-1`,revision:0,connected,cache:connected?'READY':'EMPTY',channels:names.map((name,index)=>({id:index<4?'in'+name.at(-1).toLowerCase():'out'+(index-3),displayName:name,index,
  gainDb:id==='main'?-6:-3,muted:false,phaseInverted:false,delayMs:20,gainConfirmedFromDevice:true,
  muteConfirmedFromDevice:index===3||index===11,phaseConfirmedFromDevice:true,delayConfirmedFromDevice:true}))});
 for(const id of ['main','second'])state.devices[id]=newDevice(id,true);
 const devices=()=>({defaultDsp:state.registryMode==='managed'?'':'main',dsps:Object.entries(state.devices).map(([id,d])=>({
  id,...(d.transport==='usb'?{transport:'usb',usbDevice:d.usbDevice,ip:'',port:0}:{ip:'192.0.2.'+(id==='main'?'10':'11'),port:9761}),
  defaultDevice:state.registryMode==='static'&&id==='main',connected:d.connected}))});
 const firmwareVersion=d=>d.firmware??(state.unknownFirmware?'FIR408 unknown':'FIR408 V0113P');
 const capabilities=(id,d)=>{
  const recognized=!state.unknownFirmware&&d.cache!=='METER_ONLY'&&firmwareVersion(d)!=='FIR408 V0115P';
  const compact=name=>d.compactScalars&&d.transport!=='usb'&&name!=='phase';
  const mini=d.transport==='usb'&&['4x4MINI V010','4x4MINIPRO V010'].includes(firmwareVersion(d));
  return {dspId:id,connected:d.connected,firmwareRecognized:recognized,
   deviceVersion:firmwareVersion(d),usbProcessingWritable:!!d.usbProcessing,
   channelLinksWritable:!state.unknownFirmware&&d.connected&&(mini?d.miniLinkWrites===true:d.transport!=='usb'
    &&/^(DSP(?:204|206|408) V0104P?|FIR408 V0115P)$/.test(firmwareVersion(d))),
   presetExportSupported:d.connected&&recognized&&!mini,nativePresetWritable:d.connected&&((recognized&&d.transport!=='usb')||!!d.nativePresetDirectory),
   nativePresetDirectoryReadable:d.connected&&!!d.nativePresetDirectory,
   channelNameWritable:d.connected&&recognized&&d.transport!=='usb',
   channels:d.channels.map(c=>({...c,parameters:Object.keys(fields).map(name=>({
    name,valueType:name==='gain'||name==='delay'?'number':'boolean',
    minimum:name==='gain'?-60:0,maximum:name==='gain'?12:680,
    resolution:name==='gain'?[{fromInclusive:-60,toInclusive:-20,step:0.5},{fromInclusive:-20,toInclusive:12,step:0.1}]:[],
    writable:d.connected&&(compact(name)||recognized&&(d.transport!=='usb'||(c.id==='out8'||d.usbProcessing&&firmwareVersion(d)==='FIR408 V0113P')&&name==='gain')),
    readbackSupported:!(name==='gain'&&d.gainReadbackUnavailable)&&(compact(name)||d.cache!=='METER_ONLY'&&(name!=='mute'||c.index===3||c.index===11))}))}))};
 };
 const snapshot=id=>{
  const d=state.devices[id];if(!d)return null;
  const caps=capabilities(id,d),cache={phase:d.cache,ready:d.cache==='READY',cachedBlockCount:32,expectedBlockCount:32};
  const fingerprint=JSON.stringify([d.channels,caps,cache,d.connected]);
  if(d.fingerprint!==undefined&&d.fingerprint!==fingerprint)d.revision++;
  d.fingerprint=fingerprint;
  return structuredClone({dspId:id,instanceId:d.instanceId,revision:d.revision,connected:d.connected,channels:d.channels,capabilities:caps,settingsCache:cache});
 };
 const meters=id=>{
  const d=state.devices[id];
  return {dspId:id,connected:d.connected,deviceVersion:firmwareVersion(d),meters:{
   observedAtEpochMs:Date.now()-(state.staleMeters?10000:0),rawPayloadConfirmedFromDevice:true,
   channels:d.channels.map(c=>({id:c.id,levelDb:(state.meterLevel??-24)+c.index,
    levelConfirmedFromDevice:true,channelMappingConfirmed:true,levelCalibrationConfirmed:true,
    ...d.meterIndicators?.[c.id]}))}};
 };
 const frame=(stream,name,data)=>{if(name==='meters'){const {deviceVersion,...eventMeters}=data;data=eventMeters;}if(!stream.res.destroyed)stream.res.write(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`);};
 state.push=(name,data)=>{for(const stream of state.streams)if(!data?.dspId||data.dspId===stream.id)frame(stream,name,data);};
 state.dropStreams=()=>{for(const stream of state.streams)stream.res.destroy();};
 const sampler=setInterval(()=>{
  if(state.suppressEvents)return;
  for(const stream of state.streams){
   frame(stream,'devices',devices());
   if(stream.id){const current=snapshot(stream.id);if(!current||current.instanceId!==stream.instanceId){frame(stream,'removed',{dspId:stream.id,instanceId:stream.instanceId,message:'Removed'});stream.res.end();continue;}
    if(!state.failReads)frame(stream,'state',current);frame(stream,'meters',meters(stream.id));}
   frame(stream,'heartbeat',{serverTimeEpochMs:Date.now()});
  }
 },100);sampler.unref();
 const server=http.createServer(async(req,res)=>{
  try {
   const url=new URL(req.url,'http://fixture'),path=url.pathname;let body;
   if(req.method==='POST'){let bytes='';for await(const data of req)bytes+=data;body=JSON.parse(bytes||'{}');}
   state.requests.push({path,method:req.method,body,ifMatch:req.headers['if-match'],requestKey:req.headers['idempotency-key']});
   if(path.startsWith('/api/')&&state.linkJitter.length) {
    if(!await wait(state.linkJitter[state.linkIndex++%state.linkJitter.length],res))return;
   }
   const backendStarted=performance.now();
   const send=async(data,status=200)=>{
    const headers={'Content-Type':'application/json','Cache-Control':'no-store'};
    if(path.endsWith('/parameters/write')) {
     headers['Server-Timing']=`backend;dur=${(performance.now()-backendStarted).toFixed(3)}`;
     if(state.writeMode==='lost'){req.socket.destroy();return;}
     if(!await wait(state.replyDelayMs,res))return;
    }
    if(!res.destroyed){res.writeHead(status,headers);res.end(JSON.stringify(data));}
   };
   if(path==='/api/v1/events') {
    if(state.sseUnsupported)return send({message:'Unsupported'},404);
    const id=url.searchParams.get('dspId');if(id&&!state.devices[id])return send({message:'Unknown'},404);
    res.writeHead(200,{'Content-Type':'text/event-stream','Cache-Control':'no-store'});res.flushHeaders();
    const stream={id,res,instanceId:id?state.devices[id].instanceId:null};state.streams.add(stream);res.once('close',()=>state.streams.delete(stream));
    frame(stream,'devices',devices());if(id){frame(stream,'state',snapshot(id));frame(stream,'meters',meters(id));}return;
   }
   if(path==='/api/v1/dsps')return send(devices());
   if(path==='/api/v1/devices') {
    if(req.method==='GET')return send({mode:state.registryMode,persistent:state.registryMode==='managed',devices:[]});
    if(state.registryMode!=='managed')return send({message:'Managed registry unavailable'},403);
    const device={...body,id:body.id.toLowerCase()};
    state.devices[device.id]={...newDevice(device.id,false),transport:'usb',usbDevice:device.usbDevice};
    return send({created:true,device},201);
   }
   if(path.startsWith('/api/v1/dsps/')) {
    if(state.failReads&&req.method==='GET')return send({message:'Server unavailable'},503);
    const [,id,suffix]=path.match(/^\/api\/v1\/dsps\/([^/]+)(\/.*)$/)||[];
    const d=state.devices[id];if(!d)return send({message:'Unknown device'},404);
    if(suffix==='/control-state'){
     if(state.controlStateUnsupported)return send({message:'Unsupported'},404);
     const current=snapshot(id);if(!await wait(state.channelDelayMs,res))return;
     res.setHeader('ETag',`"${current.instanceId}.${current.revision}"`);return send(current);
    }
    if(suffix==='/capabilities')return send(capabilities(id,d));
    if(suffix==='/preset/directory'&&d.nativePresetDirectory)return send(d.nativePresetDirectory);
    if(suffix==='/channels'){if(!await wait(state.channelDelayMs,res))return;return send({connected:d.connected,channels:d.channels});}
    if(suffix==='/settings-cache')return send({phase:d.cache,ready:d.cache==='READY',cachedBlockCount:32,expectedBlockCount:32});
    if(suffix==='/meters')return send(meters(id));
    if(suffix==='/refresh'){d.cache='READY';return send({ok:true});}
    if(suffix==='/connection/connect'||suffix==='/connection/reconnect'){d.connected=true;d.cache='READY';return send({ok:true});}
    if(suffix==='/connection/disconnect'){d.connected=false;return send({ok:true});}
    if(d.testTone&&suffix.startsWith('/test-tone')) {
     const tone=d.testTone;
     if(req.method==='GET'&&suffix==='/test-tone')return send(tone);
     if(req.method==='POST') {
      if(d.rejectTone)return send({message:'Test tone readback failed'},500);
      if(suffix==='/test-tone/sine'){tone.sourceRaw=3;tone.sineSelectorRaw=body.raw;}
      else if(suffix==='/test-tone/off'){tone.sourceRaw=0;if(tone.sineFrequenciesHz[tone.sineSelectorRaw]===undefined)tone.sineSelectorRaw=0;}
      else if(suffix==='/test-tone/source')tone.sourceRaw={pinknoise:1,whitenoise:2}[body.source];
      else return send({message:'Unknown test tone command'},404);
      return send({connected:true});
     }
    }
    if(suffix==='/fir/upload/verified'&&req.method==='POST'){
      const current=snapshot(id);
      if(req.headers['if-match']!==`"${current.instanceId}.${current.revision}"`)return send({message:'Settings changed',current},412);
      (d.firNames??={})[body.channel]=body.name.trimEnd();
      d.revision++;
      return send({channel:body.channel,name:d.firNames[body.channel],verifiedTaps:d.badFirReceipt?0:512});
    }
    const firName=suffix.match(/^\/channels\/([^/]+)\/fir-file-name$/);
    if(firName&&req.method==='GET')return send({channel:firName[1],name:d.firNames?.[firName[1]]??''});
    const firBackup=suffix.match(/^\/channels\/([^/]+)\/fir-backup$/);
    if(firBackup&&req.method==='GET'){
      const channel=firBackup[1],coefficients=d.firCoefficients?.[channel];
      if(!coefficients)return send({message:'The DSP has no readable FIR coefficients for this channel.'},409);
      return send({channel,firmware:firmwareVersion(d),name:d.firNames?.[channel]??'',coefficients});
    }
    if(suffix.startsWith('/usb-processing/')&&d.usbProcessing) {
     const [, ,channel,kind]=suffix.split('/'),rows=d.usbProcessing[channel+'/'+kind];
     if(!rows)return send({message:'Unavailable record'},409);
     if(req.method==='GET')return send(rows);
     const row=rows.find(r=>r.band===body.band);
     if(req.headers['if-match']!==`"${d.instanceId}.${d.revision}"`)return send({message:'Stale control state'},412);
     if(!row?.writable||body.revision!==row.revision)return send({message:'Stale record'},409);
     d.revision++;row.revision+='-updated';row.values=body.values;return send(row);
    }
    if(suffix==='/links'&&req.method==='GET'&&d.links) {
     if(d.rejectLinks)return send({message:'Link readback failed'},500);
     return send({channels:d.links});
    }
    if(d.links&&req.method==='POST'&&suffix==='/links/plan') {
     const order=(a,b)=>d.channels.find(c=>c.id===a).index-d.channels.find(c=>c.id===b).index;
     const channels=[...body.channels].sort(order);
     const memberIds=body.operation==='create'?channels:d.links.find(c=>c.channelId===channels[0]).memberIds;
     d.linkPlan={operation:body.operation,channels,memberIds,firmware:firmwareVersion(d),endpoint:id,
      beforeMasks:d.links.map(c=>c.storedMask),configHash:'fixture-config',presetSignature:'fixture-preset',activeSlot:2};
     if(!await wait(d.linkPlanDelayMs,res))return;
     return send(d.linkPlan);
    }
    if(d.links&&req.method==='POST'&&suffix==='/links/apply') {
     if(JSON.stringify(body)!==JSON.stringify(d.linkPlan))return send({message:'Link plan changed'},409);
     const key=req.headers['idempotency-key'];
     if(!key)return send({message:'Idempotency-Key required'},400);
     const deliveryKey=JSON.stringify([id,key]);
     const prior=linkDeliveries.get(deliveryKey);
     if(prior)return send(prior.body,prior.status);
     state.linkAttempts.push({id,key});
     const {operation,memberIds}=body;
     const bit=id=>id.startsWith('in')?1<<(id.charCodeAt(2)-97):1<<(Number(id.slice(3))-1);
     const mask=memberIds.reduce((mask,id)=>mask|bit(id),0);
     const lost=d.loseLinkReply;
     d.loseLinkReply=null;
     // Model an observed prefix for browser recovery, without emulating wire protocol.
     const changed=lost?memberIds.slice(0,1):memberIds;
     d.links=d.links.map(c=>changed.includes(c.channelId)?{
      channelId:c.channelId,ownerId:operation==='create'?memberIds[0]:c.channelId,
      memberIds:operation==='create'?memberIds:[c.channelId],
      storedMask:operation==='create'?(c.channelId===memberIds[0]?mask:0):bit(c.channelId)
     }:c);
     const outcome=lost?{body:{message:'Test interruption'},status:503}:{body:{channels:d.links},status:200};
     linkDeliveries.set(deliveryKey,outcome);
     if(lost==='before-headers'){req.socket.destroy();return;}
     if(lost==='after-headers'){
      res.writeHead(outcome.status,{'Content-Type':'application/json','Content-Length':'64'});
      res.write('{');req.socket.end();return;
     }
     return send(outcome.body,outcome.status);
    }
    const crossover=suffix.match(/^\/channels\/([^/]+)\/crossover$/);
    if(crossover&&req.method==='GET') {
     if(d.rejectCrossover)return send({message:'Crossover readback failed'},500);
     return send(d.crossovers?.[crossover[1]]??{message:'Unknown crossover'},d.crossovers?.[crossover[1]]?200:404);
    }
    const pass=suffix.match(/^\/channels\/([^/]+)\/crossover\/(hp|lp)$/);
    if(pass&&req.method==='POST') {
     const record=d.crossovers?.[pass[1]];
     if(!record?.lanWriteSupported)return send({message:'Unsupported'},409);
     record[pass[2]==='hp'?'highPass':'lowPass']={frequencyHz:body.hz,slope:body.bypass?null:body.slope,bypass:body.bypass};
     return send({payloadHex:'00 01 05 32',payloadLength:8});
    }
    const namePath=suffix.match(/^\/channels\/([^/]+)\/name$/);
    if(namePath||suffix.startsWith('/preset/')) {
     const channel=d.channels.find(c=>c.id===namePath?.[1]);
     if(req.method==='GET'&&channel)return send({name:channel.storedName??channel.displayName});
     if(suffix==='/preset/export')return send({dspId:id,schemaVersion:'fir408-preset-snapshot/1',blocks:[{index:0}]});
     const current=snapshot(id);
     if(req.headers['if-match']!==`"${current.instanceId}.${current.revision}"`)return send({message:'Settings changed',current},412);
     if(channel)channel.storedName=body.name;
     d.revision++;
     if(suffix==='/preset/store')return send({slot:body.slot,name:body.name,confirmedFromDevice:true,confirmedName:body.name});
     if(suffix==='/preset/load'&&d.nativePresetDirectory)return send({payloadLength:5});
     return send({payloadHex:'00 01',payloadLength:2});
    }
    const dynamics=suffix.match(/^\/channels\/([^/]+)\/(gate|compressor|limiter)$/);
    if(dynamics&&d.dynamics) {
     const [,channel,mode]=dynamics;
     const settings=d.dynamics[channel]?.[mode];
     if(req.method==='GET')return send({connected:d.connected,[mode]:settings});
     if(!settings?.compactWritable)return send({message:'Dynamics settings unavailable'},422);
     Object.assign(settings,body);
     if(body.thresholdDb!=null)settings.thresholdDb=Math.trunc(body.thresholdDb*2)/2;
     if(mode==='limiter'&&body.kneeDb!=null)settings.kneeDb=Math.trunc(body.kneeDb);
     if(mode==='compressor')settings.ratioLabel=body.ratio;
     return send({});
    }
    const matrixRead=suffix.match(/^\/matrix\/(out[1-8])$/);
    if(matrixRead&&req.method==='GET')return send({output:d.matrix?.[matrixRead[1]]});
    if(req.method==='POST'&&['/matrix/route','/matrix/crosspoint-gain'].includes(suffix)) {
     const output=d.matrix?.[body.output];
     if(!output?.compactWritable)return send({message:'Unknown matrix settings'},422);
     if(suffix==='/matrix/route'){
      output.routedInputIds=body.inputs;
      output.routeMask=body.inputs.reduce((mask,input)=>mask|(input==='ina'?1:2),0);
     } else {
      const crosspoint=output.crosspoints.find(item=>item.inputId===body.input);
      const scale=body.db < -20 ? 2 : 10;
      const magnitude=-body.db;
      const step=Math.floor(magnitude*scale);
      crosspoint.gainDb=-(magnitude<step/scale ? step-1 : step)/scale;
     }
     return send({});
    }
    const peqRead=suffix.match(/^\/peq\/([^/]+)$/);
    if(peqRead&&req.method==='GET')return send({channel:d.peq?.[peqRead[1]]});
    const peqWrite=suffix.match(/^\/channels\/([^/]+)\/(?:input-)?peq\/(\d+)$/);
    if(peqWrite&&req.method==='POST') {
     const channel=d.peq?.[peqWrite[1]];
     if(!channel?.compactBandWritable)return send({message:'Channel is linked'},422);
     const band=channel.bands.find(b=>b.bandIndex===Number(peqWrite[2]));
     Object.assign(band,{filterType:body.type,frequencyHz:body.hz,q:body.q,
      gainDb:Math.trunc(body.gainDb*10)/10,bypass:body.bypass});
     return send({});
    }
    if(suffix==='/parameters/write'&&req.method==='POST') {
     const key=req.headers['idempotency-key'];
     if(key&&delivered.has(key)){const cached=delivered.get(key);return send(cached.body,cached.status);}
     if(!await wait(state.backendDelayMs,res))return;
     const channel=d.channels.find(c=>c.id===body.channelId);if(!channel)return send({message:'Unknown channel'},422);
     if(state.writeGate)await state.writeGate;
     const current=snapshot(id);
     if(req.headers['if-match']&&req.headers['if-match']!==`"${current.instanceId}.${current.revision}"`)return send({error:'conflict',errorCode:'revision_conflict',message:'Changed elsewhere',transmitted:false,current},412);
     state.operations.push({deviceId:id,...body,key,ifMatch:req.headers['if-match']});
     const parameter=capabilities(id,d).channels.find(c=>c.id===body.channelId).parameters.find(p=>p.name===body.parameter);
     const normalized=body.parameter==='gain'?gainValueAt(body.value,parameter):
      body.parameter==='delay'?Math.trunc(body.value*96)/96:body.value;
     const uncertain=state.writeMode==='uncertain';const status=uncertain?'UNCERTAIN':body.verify?'VERIFIED':'ACKNOWLEDGED';
     if(!uncertain){channel[fields[body.parameter]]=normalized;channel[confirmed[body.parameter]]=body.verify;}
     if(!d.compactScalars)d.cache='STALE';
     const outcome={requestId:'browser-fixture',dspId:id,channelId:body.channelId,parameter:body.parameter,requestedValue:body.value,normalizedValue:normalized,status,acknowledged:true,transmitted:true,
       readback:body.verify?{value:uncertain?normalized+1:normalized,receiveRevision:2,observedAtEpochMs:Date.now(),blockIndex:'1C'}:null,errorCode:uncertain?'readback_mismatch':null};
     if(key)delivered.set(key,{body:outcome,status:uncertain?409:200});
     return send(outcome,uncertain?409:200);
    }
    return send({message:'Unknown route'},404);
   }
   if(path==='/app'){res.writeHead(302,{Location:'/app/'});res.end();return;}
   if(!path.startsWith('/app/')){res.writeHead(404);res.end();return;}
   const entry=path==='/app/'||path==='/app/index.html';
   const asset=entry?'console/index.html':path.slice(5);
   if(!/^(?:console\/)?[a-z0-9-]+\.(?:m?js|css|json|html|svg)$/.test(asset)){res.writeHead(404);res.end();return;}
   let bytes=await readFile(new URL(asset,root));
   if(entry)bytes=bytes.toString().replace('<head>','<head><base href="./console/">')
       .replace('<body>', '<body data-console-host="true" data-read-only="'+(state.readOnly===true)+'">');
   const ext=asset.slice(asset.lastIndexOf('.'));
   res.writeHead(200,{'Content-Type':(ext==='.js'?'text/javascript':ext==='.json'?'application/json':mime[ext])+'; charset=utf-8','Cache-Control':'no-store',
    'Content-Security-Policy':"default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self' https://api.openai.com/v1/responses http://127.0.0.1:17840; base-uri 'self'; form-action 'self'; frame-ancestors 'none'"});res.end(bytes);
  }catch(error){if(!res.headersSent)res.writeHead(500);res.end(error.message);}
 });
 await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
 state.url=`http://127.0.0.1:${server.address().port}`;
 state.close=()=>new Promise(resolve=>{clearInterval(sampler);server.closeAllConnections();server.close(resolve);});
 state.posts=()=>state.requests.filter(r=>r.method==='POST');
 return state;
}

function wait(milliseconds,response) {
 if(!milliseconds)return Promise.resolve(true);
 return new Promise(resolve=>{
  let done=false;const finish=value=>{if(done)return;done=true;clearTimeout(timer);response.off('close',closed);resolve(value);};
  const closed=()=>finish(false);const timer=setTimeout(()=>finish(true),milliseconds);timer.unref();response.once('close',closed);
 });
}

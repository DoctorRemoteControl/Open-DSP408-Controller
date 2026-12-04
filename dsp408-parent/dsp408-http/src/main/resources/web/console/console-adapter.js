// The browser selects one persistent Java registry entry. Every device request uses its explicit ID.
import { DspSession, LiveUpdates, freshMeterSample, globalInputIndicators, fieldView, meterReading } from '../model.mjs';
import { createProcessing, physical, typedDb } from '../processing.mjs';
import { createLinks } from '../links.mjs';

const scalars = {gain:'gain_db', mute:'muted', phase:'phase', delay:'delay_ms'};
const slots = ['F00', ...Array.from({length:19}, (_,i)=>'U'+String(i+1).padStart(2,'0'))];
const toneSources = ['analog','pink','white','sine'];
const javaSources = ['analoginput','pinknoise','whitenoise','sine'];
const conflict = message => Object.assign(new Error(message), {httpStatus:409});
const selectionKey = 'dsp408.selected-device';
const unknown = value => value === undefined ? null : value;

export function createHost({session=new DspSession(), storage=globalThis.localStorage,
    preferences=globalThis.sessionStorage, readOnly=globalThis.document?.body.dataset.readOnly==='true'}={}) {
  let loaded=false, epoch=0, identity, writing=false, reviewedRevision, lastNames=new Map();
  let updates;
  function watch() {
    if(updates||!globalThis.window||!globalThis.EventSource)return;
    updates=new LiveUpdates(session);
    const resume=()=>document.hidden?updates.stop():updates.start();
    document.addEventListener('visibilitychange',resume);
    window.addEventListener('pagehide',()=>updates.stop());
    window.addEventListener('pageshow',resume);
    resume();
  }
  const getFirmware=()=>session.capabilities?.deviceVersion;
  const checkedUsbPresets=()=>session.selectedDevice?.transport==='usb'&&session.capabilities?.nativePresetDirectoryReadable===true;
  const presetSlots=()=>{
    const firmware=getFirmware();
    const count=checkedUsbPresets()&&/^4x4MINI(?:PRO)? V010$/.test(firmware)?30:
      /^DSP(?:204|206|408) V0104P?$/.test(firmware)&&(checkedUsbPresets()||firmware==='DSP408 V0104')?20:19;
    return count===19?slots:['F00',...Array.from({length:count},(_,i)=>'U'+String(i+1).padStart(2,'0'))];
  };
  const scope=()=>JSON.stringify([session.deviceId,session.instanceId,getFirmware(),session.selectedDevice?.ip,
    session.selectedDevice?.port,session.selectedDevice?.usbDevice]);
  const selectionIdentity=()=>JSON.stringify([epoch,identity]);
  const version=()=>Number.isSafeInteger(session.revision)?String(session.revision+1):undefined;
  const inputs=()=>session.channels.filter(c=>c.id.startsWith('in')).map(c=>physical(c.id));
  const outputs=()=>session.channels.filter(c=>c.id.startsWith('out')).map(c=>physical(c.id));
  function current() {
    if(!session.connected||!session.settingsContext||scope()!==identity)throw conflict('Processor changed. Select the device again.');
  }
  const processing=createProcessing(session,current);
  const links=createLinks(session,storage,current);
  const recoveryKey=()=>'dsp408.uncertain:'+scope();
  function bind() {
    identity=scope();reviewedRevision=undefined;lastNames=new Map();
    if(session.connected&&preferences?.getItem(recoveryKey()))session.uncertain=true;
    processing.clear();epoch++;
  }
  async function init() {
    await session.loadDevices();
    if(!loaded) {
      const selected=preferences?.getItem(selectionKey);
      if(selected===''||session.devices.some(d=>d.id===selected))session.selectDevice(selected||null);
      await session.loadRegistry();
      loaded=true;
    }
    if(session.deviceId)await session.pollSnapshot();
  }
  function targets() {
    return session.devices.map(d=>({id:d.id,label:d.id+' · '+(d.transport==='usb'?'USB':d.ip+':'+d.port)}));
  }
  const toneReadable=()=>session.compactLanProfile||/^DSP408 V0104P?$/.test(getFirmware());
  const toneWritable=()=>session.compactLanProfile||(getFirmware()==='DSP408 V0104'&&session.selectedDevice?.transport!=='usb');
  function firChannels() {
    const target=session.selectedDevice;
    if (!session.connected || !session.capabilities?.firmwareRecognized || getFirmware()!=='FIR408 V0113P' ||
        !target || (target.transport??'tcp')!=='tcp') return [];
    return [...inputs(),...outputs()].filter(channel=>['InA','InB','Out8'].includes(channel));
  }
  function operations() {
    const readChannels=processing.readChannels();
    readChannels['fir-backup']=readChannels['fir-file-name']=firChannels();
    const reads=['meters','capabilities','status','channels','clip',...Object.keys(readChannels).filter(k=>readChannels[k].length)];
    if(session.capabilities?.firmwareRecognized||session.readOnlySettings)reads.push('names');
    if(session.linkReadSupported)reads.push('links-json','link-edit-capabilities');
    if(session.capabilities?.presetExportSupported)reads.push('dump');
    if(checkedUsbPresets())reads.push('presets-json','active-preset-slot');
    if(toneReadable())reads.push('test-tone');
    const writes=[];
    if(!readOnly) {
      if(session.cache.phase!=='METER_ONLY'&&!session.readOnlySettings)writes.push('refresh-settings');
      if(session.capabilities?.nativePresetWritable)writes.push('preset-recall','preset-store');
      if(session.linkPlanStorageKey)writes.push('link-edit-preview','link-edit-apply','link-edit-discard');
      if(readChannels['fir-file-name'].length&&session.cache.ready)writes.push('fir-upload');
      if(toneWritable())writes.push('test-tone-source','test-tone-sine');
    }
    return {reads,readChannels,writes};
  }
  async function describe() {
    await init();
    if(identity!==scope())bind();
    if(session.connected&&!session.snapshotHealthy)await session.pollSnapshot();
    const faderWriteChannels={};
    for(const operation of Object.keys(scalars)){
      faderWriteChannels[operation]=readOnly?[]:session.channels.filter(channel=>{
        const capability=session.capability(channel.id,operation);
        return capability?.writable&&capability.readbackSupported;
      }).map(channel=>physical(channel.id));
    }
    const description={faderWriteChannels,connected:session.connected, deviceId:session.deviceId, identity:selectionIdentity(), label:session.deviceId||'Java', target:{id:session.deviceId,transport:'registered'},
      transport:session.connected ? session.selectedDevice?.transport ?? 'tcp' : undefined,
      transports:['registered'], targets:targets(), inputs:inputs(),outputs:outputs(),readOnly,
      ...operations()};
    if(!readOnly)host.manage=()=>globalThis.location.assign(new URL('../registry.html',import.meta.url));
    else delete host.manage;
    watch();
    return description;
  }
  async function connect({id,transport}, selectOnly=false) {
    if(writing||transport!=='registered')throw new Error('Select a registered processor.');
    await session.loadDevices();
    if(!session.devices.some(d=>d.id===id))throw new Error('Unknown processor.');
    const previous=session.deviceId;
    session.selectDevice(id);
    try {
      await session.pollSnapshot();
      const opening=!session.connected;
      if(opening){
        if(readOnly||selectOnly)throw new Error('The selected processor is disconnected.');
        await session.connection('connect');
      }
      preferences?.setItem(selectionKey,id);bind();
      if(opening&&session.compactControls){preferences?.removeItem(recoveryKey());session.uncertain=false;}
    } catch (error) {
      session.selectDevice(previous);
      if(previous)await session.pollSnapshot().catch(()=>{});
      throw error;
    }
  }
  function selectDevice(id) {
    return connect({id,transport:'registered'},true);
  }
  async function listDevices({signal}={}) {
    const data=await session.api.request('/api/v1/dsps',{signal});
    if(!Array.isArray(data?.dsps))throw new Error('Device list is unavailable.');
    return data.dsps.map(device=>({id:device.id,label:device.id,transport:device.transport??'tcp',
      connected:device.connected===true,firmware:device.deviceInfo?.deviceVersion}));
  }
  async function disconnect() {
    if(writing)throw new Error('An operation is in progress.');
    if(session.connected&&!readOnly)await session.connection('disconnect');
    session.selectDevice(null);preferences?.setItem(selectionKey,'');bind();
  }
  function capabilities() {
    const write_channels={};
    for(const op of Object.keys(scalars)){
      write_channels['--set-'+op]=readOnly?[]:session.channels.filter(c=>{
        const cap=session.capability(c.id,op);
        const checkedUsbGain=op==='gain'&&session.selectedDevice?.transport==='usb'&&
          session.capabilities?.deviceVersion==='FIR408 V0113P'&&session.capabilities?.usbProcessingWritable;
        return cap?.writable&&(!checkedUsbGain||session.independent(c.id))&&session.recognizedControl(op)&&(!(session.requiresVerification||preferences?.getItem('dsp408.verify')==='on')||cap.readbackSupported);
      }).map(c=>physical(c.id));
    }
    write_channels['--set-name']=!readOnly&&session.capabilities?.channelNameWritable?[...inputs(),...outputs()]:[];
    for(const [op,ids] of Object.entries(processing.writeChannels()))write_channels['--set-'+op]=readOnly?[]:ids;
    return {firmware:getFirmware(),fir_import_channels:!readOnly&&session.cache.ready?firChannels():[],write_channels, preset_write:!readOnly&&session.capabilities?.nativePresetWritable===true,
      preset_slots:presetSlots(), ...operations()};
  }
  function statusRow(c) {
    const phase=fieldView(c,'phase').value;
    return {id:physical(c.id),name:lastNames.get(c.id)??c.storedName??c.displayName,
      gain_db:fieldView(c,'gain').value, muted:fieldView(c,'mute').value,delay_ms:fieldView(c,'delay').value,
      phase:phase===null?null:phase?'inverted':'normal',
      evidence:Object.fromEntries(Object.keys(scalars).map(op=>[op,fieldView(c,op).confirmed?'verified':fieldView(c,op).dirty?'acknowledged':'cached']))};
  }
  function meterSample(envelope, channelIds) {
    const now=Date.now();
    const channels=channelIds.map(id=>{
      const reading=meterReading(envelope,id,now);
      const raw=envelope.meters?.channels?.find(row=>row.id===id);
      return {id:physical(id),level_db:reading.fresh&&!reading.editorScale?reading.value:null,
        editor_level_db:reading.editorScale?(reading.fresh?reading.value:null):undefined,
        clip:reading.fresh?unknown(raw?.clipActive):null,
        limiter_active:reading.fresh&&raw?.limiterMappingConfirmed&&raw?.limiterConfirmedFromDevice?unknown(raw.limiterActive):null,
        output_dynamics:raw?.outputDynamics?{overview_indicator:reading.fresh?unknown(raw.outputDynamics.overviewIndicatorActive):null}:undefined};
    });
    return {firmware:envelope.deviceVersion,channels,mini_input:globalInputIndicators(envelope,now),
      meter_fresh:freshMeterSample(envelope,now),recorded_at:envelope.meters?.observedAtEpochMs?new Date(envelope.meters.observedAtEpochMs).toISOString():null};
  }
  async function meters() {
    if(session.streamStatus!=='live'||!session.meters)await session.pollMeters();
    current();
    // The target-bound SSE frame follows its control-state frame. Older servers omit firmware on SSE.
    const envelope={...session.meters,deviceVersion:session.meters?.deviceVersion??getFirmware()};
    if(envelope.deviceVersion!==getFirmware())throw conflict('The DSP firmware has changed.');
    return {...meterSample(envelope,session.channels.map(c=>c.id)),settings_version:version()};
  }
  async function readDeviceMeters(id,{signal}={}) {
    const envelope=await session.api.request('/api/v1/dsps/'+encodeURIComponent(id)+'/meters',{signal});
    if(envelope?.dspId!==id)throw conflict('Meter data belongs to another device.');
    return meterSample(envelope,(envelope.meters?.channels??[]).map(row=>row.id));
  }
  async function readTone(){
    const raw=await session.readTestTone();current();
    return {firmware:getFirmware(),source_raw:raw.sourceRaw,source:toneSources[raw.sourceRaw]??null,
      sine_selector_raw:raw.sineSelectorRaw,sine_frequency_hz:raw.sineFrequenciesHz?.[raw.sineSelectorRaw]??null,
      writable:!readOnly&&toneWritable()&&raw.writable!==false};
  }
  async function read(operation,query) {
    if(operation==='meters')return meters();
    if(session.streamStatus!=='live')await session.pollSnapshot();
    current();
    if(operation==='capabilities'){
      if(session.capabilities?.usbProcessingWritable){
        try {await session.readChannelLinks();} catch { /* Unknown links disable processing edits. */ }
        current();
      }
      return capabilities();
    }
    if(!operations().reads.includes(operation))throw new Error('This operation is unavailable on the selected processor.');
    if(operation==='status') {
      reviewedRevision=session.revision;
      return {firmware:getFirmware(),settings_version:version(),preset_name:session.activePresetName,channels:session.channels.map(statusRow),cache_phase:session.cache.phase};
    }
    if(operation==='links-json'||operation==='link-edit-capabilities')return links.read();
    if(operation==='test-tone')return readTone();
    if(operation==='presets-json'||operation==='active-preset-slot'){
      const baseline=version();
      const directory=await session.settingsRequest('/preset/directory',{timeout:90000});
      current();
      if(baseline!==version())throw conflict('Preset settings changed. Read settings again.');
      return operation==='presets-json'?{...directory,settings_version:baseline}:
        {slot:directory.active_slot,settings_version:baseline};
    }
    if(operation==='fir-file-name'){
      if(!firChannels().includes(query.channel))throw new Error('FIR name readback unavailable for this channel.');
      const id=query.channel.toLowerCase();
      const reply=await session.settingsRequest('/channels/'+id+'/fir-file-name');
      if(reply?.channel!==id||typeof reply.name!=='string')throw new Error('Invalid FIR filename readback.');
      return {channel:query.channel,name:reply.name,settings_version:version()};
    }
    if(operation==='fir-backup'){
      if(!firChannels().includes(query.channel))throw new Error('FIR coefficient readback unavailable for this channel.');
      const id=query.channel.toLowerCase();
      const reply=await session.settingsRequest('/channels/'+id+'/fir-backup',{timeout:90000});
      current();
      if(reply?.channel!==id||reply.firmware!==getFirmware())throw new Error('Invalid FIR coefficient readback.');
      return {...reply,channel:query.channel};
    }
    if(operation==='dump'){
      const data=await session.settingsRequest('/preset/export',{timeout:90000});
      if(data.dspId!==session.deviceId||!data.blocks?.length)throw new Error('Preset snapshot unavailable.');
      return data;
    }
    if(operation==='names'){
      for(const c of session.channels){
        const {name}=await session.settingsRequest('/channels/'+c.id+'/name');current();
        if(typeof name==='string')lastNames.set(c.id,name);
      }
      return {text:session.channels.map(c=>physical(c.id)+' '+(lastNames.get(c.id)??'—')).join('\n')+'\n'};
    }
    if(operation==='channels'||operation==='clip')return {text:JSON.stringify(operation==='clip'?await meters():session.channels.map(statusRow),null,2)+'\n'};
    return {...await processing.read(operation,query),settings_version:version()};
  }
  async function write(op,b,signal,query,faderBinding) {
    if(readOnly)throw Object.assign(new Error('Monitoring is read-only.'),{httpStatus:403});
    current();
    const supported=operations().writes.includes(op);
    if(op==='refresh-settings'&&supported){await session.refreshDevice();preferences?.removeItem(recoveryKey());return {ok:true};}
    if(session.uncertain)throw new Error('Write outcome uncertain. Refresh or reconnect before editing.');
    const captured=reviewedRevision;
    const faderScalar=faderBinding===true&&Object.hasOwn(scalars,op);
    if(faderScalar&&!b.settings_version)throw conflict('Settings changed. Read the current values before editing.');
    const requestEpoch=epoch,selectionGeneration=session.generation;
    const delay=faderScalar?session.writeDelayMs:0;
    if(delay>0){
      await new Promise(resolve=>setTimeout(resolve,delay));
      signal?.throwIfAborted();current();
    }
    await session.pollSnapshot();current();
    if(faderScalar&&(requestEpoch!==epoch||selectionGeneration!==session.generation))
      throw conflict('Processor changed during the request.');
    if(op==='fir-upload') {
      if(!query.settings_version||query.settings_version!==version())throw conflict('Settings changed. Review the FIR upload again.');
      if(!session.cache.ready||!firChannels().includes(query.channel))throw new Error('FIR upload unavailable for this channel.');
      if(typeof query.value!=='string'||!(/^[ -~]{1,8}$/).test(query.value)||!query.value.trim())throw new Error('Invalid FIR filename.');
      const {FIR_MAX_BYTES,FIR_TAPS,parseFirText,exportFirText}=await import('./fir-design.js');
      if(!(b instanceof Blob)||b.size>FIR_MAX_BYTES)throw new Error('Invalid FIR coefficient file.');
      const baseline=session.revision;
      const coefficients=exportFirText(parseFirText(await b.text()));
      signal?.throwIfAborted();current();
      if(query.settings_version!==version())throw conflict('Settings changed. Review the FIR upload again.');
      const channel=query.channel.toLowerCase();
      try {
        const reply=await session.conditionalEdit('/fir/upload/verified',{channel,name:query.value,coefficients},baseline);
        if(reply?.channel!==channel||reply.name!==query.value.trimEnd()||reply.verifiedTaps!==FIR_TAPS)throw new Error('Missing FIR coefficient readback.');
        return {ok:true,outcome:'verified',readback:reply};
      } finally {if(session.uncertain)preferences?.setItem(recoveryKey(),'1');}
    }
    if(b.settings_version&&b.settings_version!==version())throw conflict('Settings changed. Read the current values before editing.');
    signal?.throwIfAborted();
    const id=b.channel?.toLowerCase();
    const writable=id&&capabilities().write_channels['--set-'+op]?.includes(physical(id));
    if(!supported&&!writable)throw new Error('This operation is unavailable on the selected processor.');
    if(Object.hasOwn(scalars,op)){
      if(captured===undefined||captured!==session.revision)throw conflict('Settings changed. Read channel status again.');
      let value;
      if(op==='mute'||op==='phase'){
        const choices=op==='mute'?['off','on']:['normal','inverted'];
        if(!choices.includes(b.value))throw new Error('Invalid channel value.');
        value=b.value===choices[1];
      }else value=op==='gain'?typedDb(b.value,'gain',-60,12):Number(b.value);
      if(!faderScalar)session.setVerification(session.requiresVerification||preferences?.getItem('dsp408.verify')==='on');
      let result;
      try {result=await session.write(id,op,value,fieldView(session.channel(id),op).value,captured,
        faderScalar?{requireVerified:true,signal}:undefined);}
      finally {if(session.uncertain)preferences?.setItem(recoveryKey(),'1');}
      if(!result||!['ACKNOWLEDGED','VERIFIED'].includes(result.status))throw new Error(result?.message||'The write outcome is uncertain.');
      if(faderScalar&&session.revision===captured){
        // A verified value can arrive before the event stream publishes its revision.
        await session.pollSnapshot();current();
        if(session.revision===captured)throw new Error('The updated DSP settings revision is unavailable.');
      }
      const reply={ok:true,outcome:result.status.toLowerCase()};
      if(result.status==='VERIFIED')reply.readback=statusRow(session.channel(id));
      return reply;
    }
    if(op==='name'){
      if(captured!==session.revision)throw conflict('Settings changed. Review the channel name.');
      const path='/channels/'+id+'/name';
      const {name}=await session.settingsRequest(path);current();
      const displayed=lastNames.get(id)??session.channel(id)?.storedName;
      if(displayed!==undefined&&name!==displayed)throw conflict('The stored channel name has changed.');
      await session.conditionalEdit(path,{name:b.value,previousName:name},captured);
      const confirmed=await session.settingsRequest(path);
      if(confirmed.name!==b.value)throw new Error('Channel name readback mismatch.');
      lastNames.set(id,confirmed.name);
      return {ok:true,outcome:'verified',readback:statusRow(session.channel(id))};
    }
    if(op.startsWith('link-edit-'))return links.write(op,b);
    if(op.startsWith('test-tone-')){
      const before=await readTone();
      if(!before.writable)throw new Error('Test tone is read-only.');
      const source=op==='test-tone-sine'?'sine':b.value;
      if(!toneSources.includes(source))throw new Error('Unknown test-tone source.');
      const raw=op==='test-tone-sine'?Number(b.value):before.sine_selector_raw;
      await session.writeTestTone(javaSources[toneSources.indexOf(source)],raw);
      const after=await readTone();
      if(after.source!==source||(source==='sine'&&after.sine_selector_raw!==raw))throw new Error('Test tone readback mismatch.');
      return {ok:true,outcome:'verified',readback:after};
    }
    if(op==='preset-recall'||op==='preset-store'){
      const store=op==='preset-store';
      if(!presetSlots().includes(b.value)||(store&&b.value==='F00'))throw new Error('Invalid preset slot.');
      const args=store?{slot:b.value,name:b.arg1}:{slot:b.value};
      const usb=checkedUsbPresets();
      if(usb){
        if(!b.settings_version)throw conflict('Read the preset directory before editing.');
        const previous=store?b.arg2:b.arg1;
        if(previous!==undefined)args.previous_name=previous;
      }
      const baseline=usb?session.revision:captured;
      let reply;
      try {reply=await session.conditionalEdit('/preset/'+(store?'store':'load'),args,baseline);}
      finally {if(session.uncertain)preferences?.setItem(recoveryKey(),'1');}
      if(store?reply.confirmedFromDevice!==true||reply.slot!==b.value||reply.confirmedName!==b.arg1.replace(/ +$/,''):!(reply.payloadLength>0))throw new Error('Preset command could not be confirmed.');
      processing.clear();lastNames.clear();
      return {ok:true,outcome:store||usb?'verified':'acknowledged'};
    }
    try {return await processing.write(op,id,b);}
    finally {if(session.uncertain)preferences?.setItem(recoveryKey(),'1');}
  }
  const host={describe,listTargets:async()=>{await session.loadDevices();return targets();},connect,disconnect,listDevices,selectDevice,readDeviceMeters,
    async request(operation,{method='GET',query={},body={},signal,deviceId,identity:expectedIdentity,faderBinding}={}) {
      signal?.throwIfAborted();current();
      if((deviceId!==undefined&&deviceId!==session.deviceId)||
        (expectedIdentity!==undefined&&expectedIdentity!==selectionIdentity()))throw conflict('Processor changed. Select the device again.');
      const generation=epoch;
      if(!['GET','POST'].includes(method))throw new Error('Unsupported request method.');
      if(method==='POST'&&writing)throw new Error('Another operation is in progress.');
      if(method==='POST')writing=true;
      try{
        const reply=await (method==='POST'?write(operation,body,signal,query,faderBinding):read(operation,query));
        if(epoch!==generation)throw conflict('Processor changed during the request.');
        return reply;
      }catch(error){
        if(error.status&&!error.httpStatus)error.httpStatus=error.status===412?409:error.status;
        throw error;
      }finally{if(method==='POST')writing=false;}
    }};
  return host;
}

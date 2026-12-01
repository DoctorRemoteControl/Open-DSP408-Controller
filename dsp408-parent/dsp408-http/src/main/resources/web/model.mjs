const FIELDS = {gain:'gainDb',mute:'muted',phase:'phaseInverted',delay:'delayMs'};
const CONFIRMED = {gain:'gainConfirmedFromDevice',mute:'muteConfirmedFromDevice',phase:'phaseConfirmedFromDevice',delay:'delayConfirmedFromDevice'};
const DIRTY = {gain:'gainDirty',mute:'muteDirty',phase:'phaseDirty',delay:'delayDirty'};
const STATUSES = new Set(['VERIFIED','ACKNOWLEDGED','REJECTED','UNCERTAIN']);
const numeric = value => typeof value === 'number' && Number.isFinite(value);
const newRequestKey = () => Array.from(crypto.getRandomValues(new Uint8Array(16)),byte=>byte.toString(16).padStart(2,'0')).join('');

export class ApiError extends Error {
  constructor(message, status=0, body=null) { super(message);this.name='ApiError';this.status=status;this.body=body; }
}

export class HttpApi {
  constructor(fetcher=globalThis.fetch.bind(globalThis),clock=()=>performance.now()) { this.fetcher=fetcher;this.clock=clock;this.lastWriteTiming=null; }
  async request(path, {method='GET',body,timeout=5000,requestKey,preferImmediate=false,expectedEtag,signal}={}) {
    const started=this.clock();let backendMs=null,status=0;
    const abort=new AbortController();
    const timer=setTimeout(()=>abort.abort(),timeout);
    try {
      const response=await this.fetcher(path, {method,credentials:'same-origin',cache:'no-store',
        headers:{'Accept':'application/json',...(body===undefined?{}:{'Content-Type':'application/json'}),...(requestKey?{'Idempotency-Key':requestKey}:{}),...(preferImmediate?{Prefer:'wait=0'}:{}),...(expectedEtag?{'If-Match':expectedEtag}:{})},
        body:body===undefined?undefined:JSON.stringify(body),signal:signal ? AbortSignal.any([signal,abort.signal]) : abort.signal});
      status=response.status;
      const timing=response.headers?.get('Server-Timing')?.match(/(?:^|,)\s*backend\s*;\s*dur=([0-9.]+)/);
      if(timing&&Number.isFinite(Number(timing[1])))backendMs=Number(timing[1]);
      let data;
      try { data=await response.json(); } catch { throw new ApiError('The server returned an unreadable response.',response.status); }
      if(!response.ok)throw new ApiError(data.message || `Server returned HTTP ${response.status}.`,response.status,data);
      return data;
    } catch(error) {
      if(error instanceof ApiError)throw error;
      throw new ApiError(error.name==='AbortError'?'The server response timed out.':'The server could not be reached.');
    } finally {
      clearTimeout(timer);
      if(method==='POST'&&path.endsWith('/parameters/write')) {
        const totalMs=Math.max(0,this.clock()-started);
        this.lastWriteTiming={requestKey,totalMs,backendMs,outsideBackendMs:backendMs===null?null:Math.max(0,totalMs-backendMs),status};
      }
    }
  }
}

export function fieldView(channel, parameter) {
  const raw=channel?.[FIELDS[parameter]];
  const known=['mute','phase'].includes(parameter)?typeof raw==='boolean':numeric(raw);
  return {value:known?raw:null,confirmed:known&&channel?.[CONFIRMED[parameter]]===true,dirty:channel?.[DIRTY[parameter]]===true};
}

export function freshMeterSample(envelope, now) {
  const meters=envelope?.meters;
  const age=numeric(meters?.observedAtEpochMs)?now-meters.observedAtEpochMs:Infinity;
  return envelope?.connected===true&&meters?.rawPayloadConfirmedFromDevice===true&&age>=-1000&&age<=2500;
}

export function globalInputIndicators(envelope, now=Date.now()) {
  if(!freshMeterSample(envelope,now))return null;
  const {globalInputSignal,globalInputClip}=envelope.meters;
  const signal=typeof globalInputSignal==='boolean'?globalInputSignal:null;
  const clip=typeof globalInputClip==='boolean'?globalInputClip:null;
  return signal===null&&clip===null?null:{signal,clip};
}

export function meterReading(envelope, id, now=Date.now()) {
  const meters=envelope?.meters;
  const value=meters?.channels?.find(channel=>channel.id===id);
  const version=envelope?.deviceVersion;
  const classicFirmware=/^DSP(?:204|206|408) V0104P?$/.test(version??'');
  const classicEditorScale=version==='DSP408 V0104'&&value?.levelCalibrationConfirmed===false;
  const hasEditorLevel=numeric(value?.editorLevelDb);
  const editorScale=hasEditorLevel||classicEditorScale;
  const levelDb=hasEditorLevel?value.editorLevelDb:value?.levelDb;
  const mapped=value?.channelMappingConfirmed===true||(hasEditorLevel&&value?.editorChannelMappingConfirmed===true);
  const known=value?.levelConfirmedFromDevice===true && mapped
    && (value.levelCalibrationConfirmed===true||editorScale) && numeric(levelDb);
  const sampleFresh=freshMeterSample(envelope,now);
  const fresh=known&&sampleFresh;
  const dynamics=value?.outputDynamics;
  const limiterKnown=value?.limiterConfirmedFromDevice===true&&value?.limiterMappingConfirmed===true;
  const clip=fresh?(classicFirmware?value.clipActive??null:value.clipActive===true):false;
  return {value:known?levelDb:null,fresh,editorScale,clip,
    panelLimit:classicFirmware?(sampleFresh?dynamics?.overviewIndicatorActive??null:null):undefined,
    compressing:sampleFresh&&dynamics?.compressorIndicatorActive===true,
    limiting:sampleFresh&&limiterKnown&&(dynamics?dynamics.limiterIndicatorActive===true:value.limiterActive===true)};
}

function gainBands(capability) {
  return (capability?.resolution||[]).filter(band=>numeric(band.fromInclusive)&&numeric(band.toInclusive)
    &&numeric(band.step)&&band.step>0&&band.fromInclusive<=band.toInclusive).sort((a,b)=>a.fromInclusive-b.fromInclusive);
}
export function gainValueAt(value,capability) {
  if(!numeric(value)||value<capability.minimum||value>capability.maximum)throw new Error('Gain is outside the supported range.');
  const band=gainBands(capability).find(band=>value>=band.fromInclusive&&value<=band.toInclusive);
  if(!band)throw new Error('Gain resolution is unavailable.');
  const lower=Math.floor((value-band.fromInclusive)/band.step);
  const midpoint=Number((band.fromInclusive+(lower+0.5)*band.step).toFixed(10));
  const normalized=band.fromInclusive+(value>=midpoint?lower+1:lower)*band.step;
  return Number(Math.max(capability.minimum,Math.min(capability.maximum,normalized)).toFixed(10));
}
export function nextGainValue(value,direction,capability) {
  if(direction!==1&&direction!==-1)throw new Error('Gain direction must be one step.');
  const current=gainValueAt(value,capability);
  const band=gainBands(capability).find(band=>direction>0
    ?current>=band.fromInclusive&&current<band.toInclusive
    :current>band.fromInclusive&&current<=band.toInclusive);
  if(!band)return current;
  return gainValueAt(Math.max(capability.minimum,Math.min(capability.maximum,current+direction*band.step)),capability);
}

/** Owns one browser's selected device and its on-demand parameter reads. */
export class DspSession {
  constructor(api=new HttpApi()) {
    this._uncertainDevices=new Set();this._mutationRevision=0;this._retiredInstances=new Set();this._nextWriteAt=0;this.streamStatus='idle';
    this.api=api;this.devices=[];this.deviceId=null;this.registryMode=null;this.generation=0;this.listeners=new Set();
    this.pending=null;this.actionBusy=false;this._snapshotFlight=null;this._meterFlight=null;this._devicesFlight=null;
    this._reset();
  }
  _reset() {
    this.crossoverRecords=new Map();this._crossoverReads=new Map();this._crossoverRevision=0;this.linkGroups=null;this._linkAttempt=0;
    this.instanceId=null;this.revision=null;this._ackFloor=null;this.controlStateSupported=null;this.conflict=null;this.capabilities=null;this.activePresetName=null;this.channels=[];this.cache={phase:'EMPTY',ready:false};this.meters=null;
    this.connected=false;this.serverReachable=false;this.snapshotHealthy=false;
    this.lastInteractionTiming=null;this._verifyChanges=false;this.uncertain=this._uncertainDevices.has(this.deviceId);this.lastResult=null;this.notice=null;this.error=null;
  }
  subscribe(listener) {this.listeners.add(listener);return ()=>this.listeners.delete(listener);}
  _emit() {
    const context=this.settingsContext;
    if(context!==this._readContext){
      this._readContext=context;this.linkGroups=null;this.crossoverRecords.clear();this._crossoverReads.clear();this._linkAttempt++;
    }
    for(const listener of this.listeners)listener(this);
  }
  _path(suffix, id=this.deviceId) {if(!id)throw new Error('Select a device first.');return `/api/v1/dsps/${encodeURIComponent(id)}${suffix}`;}
  _current(generation) {return generation===this.generation;}
  readTestTone(device=this.deviceId) {
    return this.api.request(this._path('/test-tone',device),{timeout:15000});
  }

  writeTestTone(source,raw,device=this.deviceId) {
    const command=source==='analoginput'?'off':source==='sine'?'sine':'source';
    const body=command==='off'?undefined:command==='sine'?{raw}:{source};
    return this.api.request(this._path(`/test-tone/${command}`,device),{method:'POST',body,timeout:20000});
  }

  canReadCrossover(channel) {
    return this.classicCrossovers || (this.capabilities?.firmwareRecognized &&
      this.capabilities.deviceVersion==='FIR408 V0113P' && channel.startsWith('out')) ||
      (this.readOnlySettings&&this.channels.some(row=>row.id===channel&&row.index>=4));
  }
  get readOnlySettings() {return this.cache.phase==='READ_ONLY';}
  get classicCrossovers() {
    return /^DSP(?:204|206|408) V0104P?$/.test(this.capabilities?.deviceVersion??'');
  }
  get miniUsbProfile() {
    return this.selectedDevice?.transport==='usb' && ['4x4MINI V010','4x4MINIPRO V010'].includes(this.capabilities?.deviceVersion);
  }
  get linkReadSupported() {
    return this.miniUsbProfile || this.classicCrossovers || /^FIR408 V011[35]P$/.test(this.capabilities?.deviceVersion??'');
  }
  get linkPlanKeys() {
    const device=this.selectedDevice;
    if(device?.transport==='usb')return Object.fromEntries(['4x4MINI V010','4x4MINIPRO V010'].map(firmware=>
      [firmware,'dsp408.link-plan.1:'+JSON.stringify([device.id,'usb',firmware])]));
    if((device?.transport??'tcp')!=='tcp'||!device?.ip||!(device.port>0))return {};
    return Object.fromEntries(['DSP204','DSP206','DSP408'].flatMap(model=>[model+' V0104',model+' V0104P'])
      .concat('FIR408 V0115P').map(firmware=>
      [firmware,'dsp408.link-plan.1:'+JSON.stringify([device.id,device.ip,device.port,firmware])]));
  }
  get linkPlanStorageKey() {
    const firmware=this.capabilities?.deviceVersion;
    return this.capabilities?.channelLinksWritable===true?this.linkPlanKeys[firmware]??null:null;
  }
  get canEditChannelLinks() {
    return !!(this.linkPlanStorageKey&&this.settingsContext&&!this.pending&&!this.actionBusy&&!this.uncertain);
  }
  async applyChannelLinkPlan(plan) {
    if(!this.canEditChannelLinks)throw new Error('Processor is unavailable for editing');
    const key=this.linkPlanStorageKey,requestKey=newRequestKey();
    this.actionBusy=true;
    this.crossoverRecords.clear();
    this._crossoverReads.clear();
    this._crossoverRevision++;
    this.linkGroups=null;
    this._linkAttempt++;
    this._emit();
    try {
      const result=await this.settingsRequest('/links/apply',{method:'POST',body:plan,timeout:120000,requestKey});
      if(key!==this.linkPlanStorageKey)throw new Error('Processor changed during the request');
      if(!Array.isArray(result?.channels))throw new Error('Link groups unavailable');
      this._linkAttempt++;
      this.linkGroups=result.channels;
    } finally {
      this.actionBusy=false;
      this._emit();
    }
  }
  get classicCrossoverEditsSupported() {
    return this.classicCrossovers && this.capabilities.deviceVersion!=='DSP408 V0104P'
      && this.selectedDevice?.transport!=='usb';
  }
  get settingsContext() {
    return this.connected && this.serverReachable && this.snapshotHealthy
      ? JSON.stringify([this.generation,this.deviceId,this.instanceId,this.capabilities?.deviceVersion,
          this.selectedDevice?.transport,this.readOnlySettings?this.cache.generation:null]) : null;
  }
  get crossoverContext() {
    return this.settingsContext===null?null:JSON.stringify([this.settingsContext,this._crossoverRevision]);
  }
  async readChannelLinks(device=this.deviceId) {
    const context=this.settingsContext,attempt=++this._linkAttempt;
    this.linkGroups=null;this._emit();
    const result=await this.api.request(this._path('/links',device),{timeout:15000});
    if(!context||context!==this.settingsContext||attempt!==this._linkAttempt)throw new Error('Link read superseded');
    if(!Array.isArray(result?.channels))throw new Error('Link groups unavailable');
    this.linkGroups=result.channels;this._emit();return result;
  }
  linkFor(id) { return this.linkGroups?.find(row=>row.channelId===id); }
  independent(id) {
    const row=this.linkFor(id);
    return row?.ownerId===id && row.memberIds?.length===1 && row.memberIds[0]===id;
  }

  writeCrossover(id,pass,body,device=this.deviceId) {
    return this.api.request(this._path(`/channels/${encodeURIComponent(id)}/crossover/${pass}`,device),
      {method:'POST',body,timeout:30000});
  }

  async settingsRequest(path,options={}) {
    const context=this.settingsContext;
    if(!context)throw new Error('Processor unavailable');
    const result=await this.api.request(this._path(path),options);
    if(context!==this.settingsContext)throw new Error('Processor changed during the request');
    return result;
  }

  async conditionalEdit(path,body,baseline) {
    if(this.actionBusy||this.pending||this.uncertain||!this.settingsContext)throw new Error('Processor is unavailable for editing');
    if(!this.instanceId||baseline==null)throw new Error('Read the current settings before editing');
    if(baseline!==this.revision)throw new Error('Settings changed. Review the current settings before retrying.');
    const device=this.deviceId,generation=this.generation;
    this.actionBusy=true;this._emit();
    try {
      const result=await this.settingsRequest(path,{method:'POST',body,timeout:90000,expectedEtag:`"${this.instanceId}.${baseline}"`});
      await this.pollSnapshot();
      return result;
    } catch(error) {
      if(error instanceof ApiError && (error.status===0||error.status>=500)){
        this._uncertainDevices.add(device);
        if(this._current(generation))this.uncertain=true;
      }
      if(this._current(generation)&&error.status===412&&error.body?.current)this.receiveState(error.body.current);
      throw error;
    } finally {this.actionBusy=false;this._emit();}
  }

  async readCrossover(channel,device=this.deviceId) {
    const context=this.crossoverContext,request=Symbol();
    this._crossoverReads.set(channel,request);
    this.crossoverRecords.delete(channel);
    this._emit();
    try {
      const data=await this.api.request(this._path(`/channels/${encodeURIComponent(channel)}/crossover`,device),{timeout:15000});
      if(context!==this.crossoverContext||device!==this.deviceId)throw new Error('Crossover read superseded');
      if(this._crossoverReads.get(channel)!==request)throw new Error('Crossover read superseded');
      this.crossoverRecords.set(channel,data);return data;
    } finally {
      if(this._crossoverReads.get(channel)===request)this._crossoverReads.delete(channel);
      this._emit();
    }
  }

  readDynamics(channel,processor,device=this.deviceId) {
    return this.api.request(this._path(`/channels/${encodeURIComponent(channel)}/${processor}`,device),{timeout:15000});
  }

  writeDynamics(channel,processor,body,device=this.deviceId) {
    return this.api.request(this._path(`/channels/${encodeURIComponent(channel)}/${processor}`,device),{method:'POST',body,timeout:20000});
  }

  readMatrixOutput(output,device=this.deviceId) {
    return this.api.request(this._path(`/matrix/${encodeURIComponent(output)}`,device),{timeout:15000});
  }

  writeMatrixRoutes(output,inputs,device=this.deviceId) {
    return this.api.request(this._path('/matrix/route',device),{method:'POST',body:{output,inputs},timeout:20000});
  }

  writeMatrixGain(output,input,db,device=this.deviceId) {
    return this.api.request(this._path('/matrix/crosspoint-gain',device),{method:'POST',body:{output,input,db},timeout:20000});
  }

  readPeq(channel,device=this.deviceId) {
    return this.api.request(this._path(`/peq/${encodeURIComponent(channel)}`,device),{timeout:15000});
  }

  writePeq(channel,input,band,body,device=this.deviceId) {
    return this.api.request(this._path(`/channels/${encodeURIComponent(channel)}/${input?'input-peq':'peq'}/${band}`,device),
      {method:'POST',body,timeout:20000});
  }

  async loadDevices() {
    if(this._devicesFlight)return this._devicesFlight;
    const run=(async()=>{
    try {
      const data=await this.api.request('/api/v1/dsps');
      this.receiveDevices(data);
      this._emit();return this.devices;
    } catch(error) {this.error=error.message;this.serverReachable=false;this._emit();throw error;}
    })();
    this._devicesFlight=run;
    try{return await run;}finally{if(this._devicesFlight===run)this._devicesFlight=null;}
  }
  async loadRegistry() {
    try {
      const data=await this.api.request('/api/v1/devices');
      this.registryMode=data?.mode==='managed'?'managed':null;
    } catch {this.registryMode=null;}
    this._emit();
  }
  async registerUsb(id,selector) {
    if(this.registryMode!=='managed')throw new Error('The managed device registry is unavailable.');
    if(this.pending||this.actionBusy)throw new Error('Another operation is in progress.');
    const deviceId=id.trim(),usbDevice=selector.trim();
    if(!deviceId)throw new Error('Enter a device ID.');
    this.actionBusy=true;this._emit();
    try {
      const body={id:deviceId,transport:'usb',...(usbDevice?{usbDevice}:{}),autoConnect:false};
      const result=await this.api.request('/api/v1/devices',{method:'POST',body});
      const registeredId=result?.device?.id;
      if(typeof registeredId!=='string'||!registeredId)throw new Error('The registry returned an incomplete registration.');
      // A list request started before the POST can be missing the new device.
      if(this._devicesFlight)await this._devicesFlight.catch(()=>{});
      await this.loadDevices();
      if(this.devices.some(device=>device.id===registeredId)&&this.deviceId!==registeredId)this.selectDevice(registeredId);
      return registeredId;
    } finally {this.actionBusy=false;this._emit();}
  }
  selectDevice(id) {
    this.deviceId=id;this.generation++;this._reset();this._snapshotFlight=null;this._meterFlight=null;this._emit();
  }
  get selectedDevice() {return this.devices.find(device=>device.id===this.deviceId);}
  get compactLanProfile() {
    return this.selectedDevice?.transport!=='usb' && /^(DSP204|DSP206) V0104P?$/.test(this.capabilities?.deviceVersion??'');
  }
  get compactControls() {
    return this.compactLanProfile&&!!this.capabilities?.channels.some(channel=>channel.parameters.some(
      parameter=>parameter.name!=='phase'&&parameter.writable&&parameter.readbackSupported));
  }
  recognizedControl(parameter) {
    return this.capabilities?.firmwareRecognized||(this.compactControls&&['gain','mute','delay'].includes(parameter));
  }
  get requiresVerification() {return this.selectedDevice?.transport==='usb'||this.compactControls;}
  get verifyChanges() {return this.requiresVerification||this._verifyChanges;}
  setVerification(enabled) {this._verifyChanges=enabled===true;this._emit();}
  capability(id, parameter) {return this.capabilities?.channels?.find(c=>c.id===id)?.parameters?.find(p=>p.name===parameter);}
  channel(id) {return this.channels.find(c=>c.id===id);}
  canControl(id, parameter, verify=this.verifyChanges) {
    const cap=this.capability(id,parameter);
    return !!(this.snapshotHealthy&&this.serverReachable&&this.connected&&this.capabilities?.connected
      &&this.recognizedControl(parameter)&&cap?.writable&&!this.uncertain&&!this.pending&&!this.actionBusy&&!this.rateLimited&&['idle','live','fallback'].includes(this.streamStatus)
      &&(parameter!=='gain'||gainBands(cap).length>0)&&(!verify||cap.readbackSupported)&&(fieldView(this.channel(id),parameter).value!==null||parameter==='mute'));
  }
  get writeDelayMs() {return Math.max(0,Math.ceil(this._nextWriteAt-performance.now()));}
  get rateLimited() {return this.writeDelayMs>0;}
  receiveDevices(data) {
    if(!Array.isArray(data?.dsps))throw new Error('Device list is unavailable.');
    this.serverReachable=true;this.error=null;
    this.devices=data.dsps.filter(device=>typeof device.id==='string'&&device.id.length>0);
    if(!this.devices.some(device=>device.id===this.deviceId)) {
      const next=this.devices.find(device=>device.id===data.defaultDsp)?.id||this.devices[0]?.id||null;
      if(next!==this.deviceId)this.selectDevice(next);
    }
    this._emit();
  }
  receiveState(data) {
    if(data?.dspId!==this.deviceId)return false;
    if(typeof data.instanceId!=='string'||!data.instanceId||!Number.isSafeInteger(data.revision)||data.revision<0
      ||!Array.isArray(data.channels)||!Array.isArray(data.capabilities?.channels)||typeof data.settingsCache?.phase!=='string')throw new Error('The selected device returned incomplete state.');
    if(this._retiredInstances.has(data.instanceId))return false;
    if(this.instanceId&&data.instanceId!==this.instanceId) {
      this._retiredInstances.add(this.instanceId);
      this.selectDevice(this.deviceId);
      this.notice={tone:'notice',message:'The processor instance changed. Previous drafts were cleared.'};
    }
    if(this.instanceId===data.instanceId&&(data.revision<this.revision||(this._ackFloor!==null&&data.revision<=this._ackFloor)))return false;
    this.instanceId=data.instanceId;this.revision=data.revision;this.controlStateSupported=true;this._ackFloor=null;
    this.capabilities=data.capabilities;this.activePresetName=data.activePresetName??null;this.channels=data.channels;this.cache=data.settingsCache;
    this.connected=data.connected===true&&data.capabilities.connected===true;
    if(!this.connected)this.linkGroups=null;
    this.serverReachable=true;this.snapshotHealthy=true;this.error=null;this._emit();return true;
  }
  receiveMeters(data) {
    if(data?.dspId!==this.deviceId)throw new Error('Meter data belongs to another device.');
    this.meters=data;if(data.connected===false)this.connected=false;this._emit();
  }
  setStreamStatus(status) {
    this.streamStatus=status;
    if(!['idle','live','fallback'].includes(status))this.snapshotHealthy=false;
    this._emit();
  }
  removeInstance(data) {
    if(data?.dspId!==this.deviceId||(this.instanceId&&data.instanceId!==this.instanceId))return;
    if(this.instanceId)this._retiredInstances.add(this.instanceId);
    this.selectDevice(null);this.notice={tone:'notice',message:'The selected processor was removed. Select a current processor.'};this._emit();
  }
  async _readSnapshot(id, timeout=5000) {
    const generation=this.generation;
    if(this.controlStateSupported!==false) {
      try{return {state:await this.api.request(this._path('/control-state',id),{timeout})};}
      catch(error){
        if(![404,405,501].includes(error.status))throw error;
        if(!this._current(generation))return {};
        this.controlStateSupported=false;
      }
    }
    const [caps,channels,cache]=await Promise.all([
      this.api.request(this._path('/capabilities',id),{timeout}),this.api.request(this._path('/channels',id),{timeout}),
      this.api.request(this._path('/settings-cache',id),{timeout})]);
    return {caps,channels,cache};
  }
  async pollSnapshot() {
    if(!this.deviceId||this.pending)return;
    if(this._snapshotFlight)return this._snapshotFlight;
    const generation=this.generation,id=this.deviceId,revision=this._mutationRevision;
    const run=(async()=>{
      try {
        const snapshot=await this._readSnapshot(id);
        if(!this._current(generation)||this.pending||revision!==this._mutationRevision)return;
        if(snapshot.state){this.receiveState(snapshot.state);return;}
        const {caps,channels,cache}=snapshot;
        if(caps.dspId!==id||!Array.isArray(caps.channels)||!Array.isArray(channels.channels)||typeof cache.phase!=='string')throw new Error('The selected device returned incomplete state.');
        this.capabilities=caps;this.channels=channels.channels;this.cache=cache;
        this.connected=channels.connected===true&&caps.connected===true;
        this.serverReachable=true;this.snapshotHealthy=true;this.error=null;
      } catch(error) {
        if(this._current(generation)&&revision===this._mutationRevision&&!this.pending){this.serverReachable=false;this.snapshotHealthy=false;this.error=error.message;}
        throw error;
      } finally {if(this._current(generation))this._emit();}
    })();
    this._snapshotFlight=run;
    try {return await run;} finally {if(this._snapshotFlight===run)this._snapshotFlight=null;}
  }
  async pollMeters() {
    if(!this.deviceId||this._meterFlight)return;
    const generation=this.generation,id=this.deviceId;
    const run=this.api.request(this._path('/meters',id));this._meterFlight=run;
    try {
      const meters=await run;
      if(this._current(generation)) {
        if(meters.dspId!==id)throw new Error('Meter data belongs to another device.');
        this.meters=meters;if(meters.connected===false)this.connected=false;this._emit();
      }
    } catch(error) {
      if(this._current(generation)){this.serverReachable=false;this.error=error.message;this._emit();}
      throw error;
    } finally {if(this._meterFlight===run)this._meterFlight=null;}
  }
  async connection(action) {
    if(!['connect','disconnect','reconnect'].includes(action)||this.pending||this.actionBusy)throw new Error('Another operation is in progress.');
    const id=this.deviceId,generation=this.generation;this.actionBusy=true;this.notice=null;this._emit();
    try {
      await this.api.request(this._path(`/connection/${action}`,id),{method:'POST',body:{},timeout:60000});
      if(this._current(generation)) {
        await this.pollSnapshot();
        if(action!=='disconnect'&&this.connected&&this.compactControls&&this.cache.phase==='METER_ONLY') {
          this._uncertainDevices.delete(id);this.uncertain=false;
        }
      }
    } catch(error) {if(this._current(generation)){this.error=error.message;this.snapshotHealthy=false;}throw error;}
    finally {this.actionBusy=false;this._emit();}
  }
  async refreshDevice() {
    if(this.pending||this.actionBusy)throw new Error('Another operation is in progress.');
    const id=this.deviceId,generation=this.generation;this.actionBusy=true;this._emit();
    try {
      await this.api.request(this._path('/refresh',id),{method:'POST',body:{},timeout:60000});
      if(!this._current(generation))return;
      // A read started before this explicit refresh cannot certify its result.
      const earlier=this._snapshotFlight;if(earlier)await earlier.catch(()=>{});
      if(!this._current(generation))return;
      await this.pollSnapshot();
      if(!this._current(generation))return;
      if(!this.cache.ready)throw new Error('The full snapshot is not READY yet.');
      this._uncertainDevices.delete(id);this.uncertain=false;this.lastResult=null;this.notice={tone:'success',message:'Full device snapshot refreshed.'};
    } catch(error) {if(this._current(generation))this.error=error.message;throw error;}
    finally {this.actionBusy=false;this._emit();}
  }
  async write(id, parameter, value, expected=fieldView(this.channel(id),parameter).value, reviewedRevision,
    {requireVerified=false,signal}={}) {
    signal?.throwIfAborted();
    const verify=requireVerified||this.verifyChanges;
    if(this.pending||this.actionBusy||this.rateLimited)throw new Error('Another operation is busy. Please wait briefly.');
    if(!this.canControl(id,parameter,verify))throw new Error('This control is unavailable. Check connection, capabilities and recovery status.');
    const cap=this.capability(id,parameter);
    if(cap.valueType==='boolean'?typeof value!=='boolean':!numeric(value)||value<cap.minimum||value>cap.maximum)throw new Error('Enter a valid value within the supported range.');
    const device=this.deviceId,generation=this.generation,instance=this.instanceId;
    const token={deviceId:device,channelId:id,parameter};this._mutationRevision++;this.pending=token;this.notice=null;this.conflict=null;this._emit();
    const started=this.api.clock?this.api.clock():performance.now();
    let transmitted=false,requestKey=null,writeRevision=null;
    try {
      let current,expectedEtag;
      if(this.controlStateSupported!==false) {
        const snapshot=await this._readSnapshot(device,1500);
        if(!this._current(generation))return null;
        if(snapshot.state) {
          current=snapshot.state;
          this.receiveState(current);
          if(!this._current(generation)||this.instanceId!==instance)return null;
          if(current.revision<this.revision)throw new Error('Newer state arrived while checking this edit. Review the current value.');
          if(reviewedRevision!==undefined&&current.revision!==reviewedRevision)
            throw Object.assign(new Error('Settings changed. Review the current values.'),{httpStatus:409});
          writeRevision=current.revision;expectedEtag=`"${current.instanceId}.${current.revision}"`;
        } else current=snapshot.channels;
      } else current=await this.api.request(this._path('/channels',device),{timeout:1500});
      if(!this._current(generation))return null;
      if(requireVerified&&(reviewedRevision==null||writeRevision===null))
        throw Object.assign(new Error('Read the current settings before editing.'),{httpStatus:409});
      if(!current.connected){this.connected=false;throw new Error('The device disconnected before the write.');}
      const observed=fieldView(current.channels?.find(c=>c.id===id),parameter).value;
      this.channels=current.channels;
      if((observed===null&&!(parameter==='mute'&&expected===null&&value===true))||!Object.is(observed,expected)) {
        this.conflict={channelId:id,parameter,value,current:observed};
        throw new Error('This value changed elsewhere. Review the current value and try again.');
      }
      const freshCapability=this.capability(id,parameter);
      if(!['idle','live','fallback'].includes(this.streamStatus)||!this.recognizedControl(parameter)||!freshCapability?.writable||(!freshCapability.readbackSupported&&verify))throw new Error('This control is unavailable with the current live connection or firmware capabilities.');
      signal?.throwIfAborted();
      const request={channelId:id,parameter,value,verify};
      requestKey=newRequestKey();
      transmitted=true;this._nextWriteAt=performance.now()+150;setTimeout(()=>this._emit(),160);
      let response;
      try {response=await this.api.request(this._path('/parameters/write',device),{method:'POST',body:request,timeout:2000,requestKey,preferImmediate:true,expectedEtag,signal});}
      catch(error) {
        if(error.status===412&&error.body?.errorCode==='revision_conflict'&&error.body.transmitted===false) {
          transmitted=false;
          if(this._current(generation)) {
            this.receiveState(error.body.current);
            this.conflict={channelId:id,parameter,value,current:fieldView(this.channel(id),parameter).value};
          }
          throw new Error('This value changed elsewhere. Your command was not sent. Review the current value before trying again.');
        }
        if(STATUSES.has(error.body?.status))response=error.body;else throw error;
      }
      this._validateOutcome(response,request,device);
      if(response.status==='UNCERTAIN')this._uncertainDevices.add(device);
      if(!this._current(generation))return null;
      this.lastResult=response;
      if(response.status==='UNCERTAIN')this.uncertain=true;
      if(response.status!=='REJECTED'&&!this.compactControls&&(writeRevision===null||this.revision<=writeRevision))this.cache={...this.cache,phase:'STALE',ready:false};
      if((response.status==='VERIFIED'||response.status==='ACKNOWLEDGED')&&(writeRevision===null||this.revision<=writeRevision)) {
        if(writeRevision!==null)this._ackFloor=writeRevision;
        const channel=this.channel(id);
        channel[FIELDS[parameter]]=response.normalizedValue;
        channel[CONFIRMED[parameter]]=response.status==='VERIFIED';
        channel[DIRTY[parameter]]=response.status!=='VERIFIED';
      }
      this.notice={tone:response.status==='VERIFIED'?'success':response.status==='ACKNOWLEDGED'?'notice':'error',
        message:response.message||{VERIFIED:'Fresh device readback verified.',ACKNOWLEDGED:'ACK only — value has not been read back.',REJECTED:'The write was rejected before transmission.',UNCERTAIN:'Outcome uncertain. Reconnect if needed, then refresh before another write.'}[response.status]};
      return response;
    } catch(error) {
      if(transmitted)this._uncertainDevices.add(device);
      if(this._current(generation)) {
        if(transmitted){this.uncertain=true;if(!this.compactControls)this.cache={...this.cache,phase:'STALE',ready:false};}
        this.notice={tone:'error',message:transmitted?'The write outcome is unknown. Do not retry; reconnect if needed, then refresh.':error.message};
        if(!transmitted&&error instanceof ApiError){this.serverReachable=false;this.snapshotHealthy=false;}
      }
      throw error;
    } finally {
      if(this._current(generation)) {
        const totalMs=(this.api.clock?this.api.clock():performance.now())-started;
        const post=transmitted&&this.api.lastWriteTiming?.requestKey===requestKey?this.api.lastWriteTiming:null;
        this.lastInteractionTiming={totalMs,backendMs:post?.backendMs??null,
          outsideBackendMs:post?.backendMs==null?null:Math.max(0,totalMs-post.backendMs)};
      }
      this._mutationRevision++;if(this.pending===token)this.pending=null;this._emit();
    }
  }
  _validateOutcome(response,request,device) {
    if(!response||!STATUSES.has(response.status)||response.dspId!==device||response.channelId!==request.channelId
      ||response.parameter!==request.parameter||typeof response.requestId!=='string'||!response.requestId)throw new Error('Unrecognized write outcome.');
    if(['VERIFIED','ACKNOWLEDGED'].includes(response.status)) {
      if(response.acknowledged!==true||response.transmitted!==true
        ||(typeof request.value==='boolean'?typeof response.normalizedValue!=='boolean':!numeric(response.normalizedValue)))throw new Error('Invalid ACK outcome.');
    }
    if(request.verify&&response.status==='ACKNOWLEDGED')throw new Error('Requested readback was not verified.');
    if(response.status==='VERIFIED'&&(!response.readback||!Object.is(response.readback.value,response.normalizedValue)
      ||!(response.readback.receiveRevision>0)||!(response.readback.observedAtEpochMs>0)))throw new Error('Readback confirmation is incomplete.');
    if(response.status==='REJECTED'&&(response.acknowledged!==false||response.transmitted!==false))throw new Error('Rejection has uncertain transmission.');
  }
}

/** One visible-page stream. Reconnection only reads cached state and never replays commands. */
export class LiveUpdates {
  constructor(session,{EventSource=globalThis.EventSource,visible=()=>!document.hidden}={}) {
    this.session=session;this.EventSource=EventSource;this.visible=visible;this.active=false;this.epoch=0;this.supported=false;this.fallback=false;
    session.subscribe(()=>{if(this.active&&this.binding!==session.generation)this._open();});
  }
  start() {this.stop();if(!this.visible())return;this.active=true;this._open();}
  stop() {
    this.active=false;this.epoch++;this.source?.close();this.source=null;
    clearTimeout(this.retry);clearTimeout(this.snapshotTimer);clearTimeout(this.meterTimer);clearInterval(this.watchdog);
    this.session.setStreamStatus('paused');
  }
  _current(epoch,generation) {return this.active&&this.visible()&&this.epoch===epoch&&this.session.generation===generation;}
  _open() {
    if(!this.active||!this.visible())return;
    this.source?.close();clearTimeout(this.retry);clearTimeout(this.snapshotTimer);clearTimeout(this.meterTimer);clearInterval(this.watchdog);
    const epoch=++this.epoch,generation=this.session.generation;this.binding=generation;
    if(this.fallback||!this.EventSource){this.fallback=true;this._poll(epoch,generation);return;}
    this.session.setStreamStatus('connecting');
    const path='/api/v1/events'+(this.session.deviceId?'?dspId='+encodeURIComponent(this.session.deviceId):'');
    const source=this.source=new this.EventSource(path);let lastEvent=Date.now(),failed=false;
    const current=()=>this._current(epoch,generation)&&this.source===source;
    const fail=async()=>{
      if(!current()||failed)return;failed=true;source.close();this.source=null;clearInterval(this.watchdog);
      this.session.setStreamStatus('reconnecting');
      // A target can disappear while this page is hidden, before a removal event is possible.
      try{await this.session.loadDevices();}catch{/* Reconnect remains bounded while the server is unavailable. */}
      if(!this._current(epoch,generation))return;
      if(!this.supported) {
        const unsupported=await this._unsupported();if(!this._current(epoch,generation))return;
        if(unsupported){this.fallback=true;this._open();return;}
      }
      this.retry=setTimeout(()=>{if(this._current(epoch,generation))this._open();},1000);
    };
    for(const name of ['devices','state','meters','heartbeat','removed'])source.addEventListener(name,event=>{
      if(!current())return;
      try {
        const data=JSON.parse(event.data);lastEvent=Date.now();this.supported=true;
        if(name==='devices')this.session.receiveDevices(data);
        else if(name==='state'){if(this.session.receiveState(data)&&current())this.session.setStreamStatus('live');}
        else if(name==='meters')this.session.receiveMeters(data);
        else if(name==='removed'){this.session.removeInstance(data);if(current())void fail();}
        if(name==='devices'&&!this.session.deviceId&&current())this.session.setStreamStatus('live');
      } catch {void fail();}
    });
    source.onerror=()=>{void fail();};
    this.watchdog=setInterval(()=>{if(current()&&Date.now()-lastEvent>15000)void fail();},1000);
  }
  async _unsupported() {
    const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),1500);
    try {
      const response=await this.session.api.fetcher('/api/v1/events',{headers:{Accept:'text/event-stream'},credentials:'same-origin',cache:'no-store',signal:controller.signal});
      controller.abort();return [404,405,501].includes(response.status);
    } catch {return false;}finally{clearTimeout(timer);}
  }
  _poll(epoch,generation) {
    this.session.setStreamStatus('fallback');
    const snapshot=async()=>{
      if(!this._current(epoch,generation))return;
      try {if(!this.session.deviceId||!this.lastDeviceRead||Date.now()-this.lastDeviceRead>10000){await this.session.loadDevices();this.lastDeviceRead=Date.now();}
        if(this._current(epoch,generation))await this.session.pollSnapshot();}catch{/* State exposes the read failure. */}
      if(this._current(epoch,generation))this.snapshotTimer=setTimeout(snapshot,1500);
    };
    const meters=async()=>{
      if(!this._current(epoch,generation))return;
      try{await this.session.pollMeters();}catch{/* A bounded cache poll can recover. */}
      if(this._current(epoch,generation))this.meterTimer=setTimeout(meters,400);
    };
    void snapshot();void meters();
  }
}

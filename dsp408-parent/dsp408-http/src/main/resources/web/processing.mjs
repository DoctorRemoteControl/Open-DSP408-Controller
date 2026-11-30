// Translate the Java channel DTOs and their acknowledgement/readback rules into console operations.
import {dbInRange, storedDbStep} from './console/db-steps.js';

export function typedDb(value, control, min, max) {
  if (!dbInRange(value, min, max)) throw new Error(`Expected ${min} to ${max} dB.`);
  if (typeof value === 'number') return value;
  // The compact LAN limiter accepts a fractional knee and stores its whole-dB part.
  const step = control === 'limiter-knee' ? Math.trunc(storedDbStep(value, 'peq')) : storedDbStep(value, control);
  if (!Number.isFinite(step)) throw new Error('A whole dB value is required.');
  return step;
}

export function physical(id) {
  if(/^in[a-d]$/i.test(id))return 'In'+id[2].toUpperCase();
  if(/^out[1-8]$/i.test(id))return 'Out'+id.slice(3);
  throw new Error('Invalid physical channel.');
}
const types={'Peak':'peak','Low Shelf':'low-shelf','High Shelf':'high-shelf','LP -6dB':'lp6',
  'LP -12dB':'lp12','HP -6dB':'hp6','HP -12dB':'hp12','All Pass 1':'allpass1','All Pass 2':'allpass2'};
const ratios=['1:1.0','1:1.1','1:1.3','1:1.5','1:1.7','1:2.0','1:2.5','1:3.0',
  '1:3.5','1:4.0','1:5.0','1:6.0','1:8.0','1:10','1:20','LIMIT'];
const dynamics={'gates-json':'gate','compressors-json':'compressor','input-compressors-json':'input-compressor','limiters-json':'limiter'};
const crossoverModes=['bypass','bw6','bs6','bw12','bs12','lr12','bw18','bs18','bw24','bs24','lr24',
  'bw30','bs30','bw36','bs36','lr36','bw42','bs42','bw48','bs48','lr48'];
const firWindows=['rect','0x01','0x02','hamming','blackman','sine','sinc','nuttall','kaiser','blackman-nuttall','blackman-harris'];
const firTypes=['bypass','lowpass','highpass','bandpass','external'];
const mode=filter=>filter?.bypass?'bypass':filter?.slope?.toLowerCase().replace(' -','')??null;
const filter=f=>({frequency_hz:f?.frequencyHz??null,mode:mode(f)});
const differed=()=>Object.assign(new Error('Settings changed. Read the current values before applying the edit.'),{httpStatus:409});
export function createProcessing(s,current){
  const previous=new Map();
  const usbChecked=()=>s.selectedDevice?.transport==='usb' && s.capabilities?.usbProcessingWritable===true;
  const usbOp=kind=>kind==='compressor'?'output-compressor':kind;
  function usbSupports(kind,id) {
    if(!usbChecked())return false;
    const input=id.startsWith('in'), fir=s.capabilities.deviceVersion==='FIR408 V0113P';
    switch(usbOp(kind)) {
      case 'fir-mode':case 'fir-generator':case 'crossover':return fir&&!input;
      case 'peq':return true;
      case 'gate':return input;
      case 'input-compressor':return input&&fir;
      case 'output-compressor':return !input&&!fir;
      case 'limiter':return !input;
      default:return false;
    }
  }
  const usbPath=(kind,id)=>'/usb-processing/'+id+'/'+usbOp(kind);
  function usbResult(kind,id,rows) {
    const channel=physical(id);
    if(kind==='peq')return {channel,bands:rows.map(({band,values:v})=>({band,frequency_hz:v.frequencyHz,q:v.q,
      gain_db:v.gainDb,type:Object.values(types)[v.type]??'unknown',bypass:v.bypass==null?null:v.bypass===1}))};
    const {values:v}=rows[0];
    if(kind==='crossover'){
      const pass=band=>{
        const row=rows.find(r=>r.band===band);
        const value=row?.values??{};
        return {frequency_hz:value.frequencyHz,mode:crossoverModes[value.mode]??null,
          ...(row?.writable===false?{writable:false}:{})};
      };
      return {channel,hp:pass(1),lp:pass(2)};
    }
    if(kind==='fir-mode')return {channel,mode:['iir','fir'][v.mode]??null};
    if(kind==='fir-generator'){
      const external=v.type===4;
      return {channel,type:firTypes[v.type]??null,window:external?null:firWindows[v.window]??null,
        window_raw:external?undefined:v.window,hp_hz:external?null:v.highPassHz,lp_hz:external?null:v.lowPassHz,
        taps:external?(v.tapIndex<=1024?v.tapIndex:null):(v.tapIndex<=24?256+32*v.tapIndex:null),writable:false};
    }
    return {channel,threshold_db:v.thresholdDb,attack_ms:v.attackMs,release_ms:v.releaseMs,hold_ms:v.holdMs,
      ratio:v.ratio,knee_db:v.kneeDb,frequency_hz:v.frequencyHz,type:v.type};
  }
  async function readUsb(kind,id) {
    const rows=await s.settingsRequest(usbPath(kind,id),{timeout:30000});
    current();
    if(!Array.isArray(rows)||!rows.length)throw new Error('Missing USB processing readback.');
    previous.set(kind+':'+id,{rows,revision:s.revision});
    return usbResult(kind,id,rows);
  }
  async function writeUsb(kind,id,b) {
    const selected=previous.get(kind+':'+id);
    const band=kind==='crossover'?({hp:1,lp:2})[b.value]:kind==='peq'?Number(b.value):0;
    const row=selected?.rows?.find(item=>item.band===band);
    if(!row?.writable || selected.revision!==s.revision)throw differed();
    let values;
    if(kind==='crossover'){
      const index=crossoverModes.indexOf(b.arg2);
      if(index<0)throw new Error('Unknown crossover slope');
      values={frequencyHz:Number(b.arg1),mode:index};
    }else if(kind==='fir-mode'){
      const index=['iir','fir'].indexOf(b.value);
      if(index<0)throw new Error('Unknown FIR/IIR mode');
      values={mode:index};
    }else if(kind==='peq'){
      const type=Object.values(types).indexOf(b.arg4);
      if(type<0||!['on','off'].includes(b.arg5))throw new Error('Invalid PEQ filter or bypass.');
      values={frequencyHz:Number(b.arg1),q:Number(b.arg2),gainDb:typedDb(b.arg3,'peq',-12,12),type,bypass:b.arg5==='on'?1:0};
    }else{
      const fields=kind==='gate'?['thresholdDb','attackMs','releaseMs','holdMs']:
        kind==='input-compressor'?['thresholdDb','ratio','attackMs','releaseMs','kneeDb','frequencyHz','type']:
        kind==='limiter'&&s.capabilities.deviceVersion==='DSP408 V0104'?['thresholdDb','attackMs','releaseMs','kneeDb']:
        ['thresholdDb','ratio','attackMs','releaseMs','kneeDb'];
      values=Object.fromEntries(fields.map((field,i)=>{
        const value=i?b['arg'+i]:b.value;
        if(field==='thresholdDb')return [field,typedDb(value,'threshold',-90,kind==='gate'?0:20)];
        if(field==='kneeDb')return [field,typedDb(value,'knee',0,12)];
        return [field,Number(value)];
      }));
    }
    const confirmed=await s.conditionalEdit(usbPath(kind,id),{band,revision:row.revision,values},selected.revision);
    current();
    if(confirmed?.band!==band||!confirmed.revision||!confirmed.values)throw new Error('Missing verified USB readback.');
    const rows=selected.rows.map(r=>r.band===band?confirmed:r);
    previous.delete(kind+':'+id);
    return {ok:true,outcome:'verified',readback:usbResult(kind,id,rows)};
  }
  const ids=rows=>rows.map(c=>physical(c.id));
  function readChannels(){
    const ch=s.channels,full=s.capabilities?.firmwareRecognized&&!s.readOnlySettings;
    const dyn=ch.filter(c=>c.compactDynamicsAvailable||full);
    const firOutputs=ids(ch.filter(c=>usbSupports('fir-mode',c.id)));
    return {'fir-mode-json':firOutputs,'fir-json':firOutputs,'peq-json':ids(ch.filter(c=>c.compactPeqAvailable||full)),'matrix-json':ids(ch.filter(c=>c.id.startsWith('out')&&(c.compactMatrixAvailable||full))),
      'crossovers-json':ids(ch.filter(c=>s.canReadCrossover(c.id))),
      'geq-json':s.capabilities?.deviceVersion==='DSP408 V0104'&&s.capabilities.firmwareRecognized
        ?ids(ch.filter(c=>c.id.startsWith('in'))):[],
      'gates-json':ids(dyn.filter(c=>c.id.startsWith('in'))),
      'input-compressors-json':full&&s.capabilities.deviceVersion==='FIR408 V0113P'?ids(ch.filter(c=>c.id.startsWith('in'))):[],
      'compressors-json':ids(dyn.filter(c=>c.id.startsWith('out')&&(c.compactDynamicsAvailable||s.capabilities?.deviceVersion==='DSP408 V0104'))),'limiters-json':ids(dyn.filter(c=>c.id.startsWith('out')))};
  }
  function writable(kind,c) {
    const record=previous.get(kind+':'+c.id);
    if(kind==='fir-generator')return false;
    if((kind==='fir-mode'||kind==='crossover')&&usbSupports(kind,c.id)){
      return s.independent(c.id)&&(!record||record.rows.some(row=>row.writable));
    }
    if(kind==='fir-mode')return false;
    if(usbChecked()&&['peq','gate','input-compressor','compressor','limiter'].includes(kind)){
      return usbSupports(kind,c.id)&&s.independent(c.id)&&(!record||record.rows.some(row=>row.writable));
    }
    if(kind==='input-compressor')return false;
    switch(kind){
      case 'peq':return c.compactPeqAvailable&&record?.compactBandWritable!==false;
      case 'matrix':return c.compactMatrixAvailable&&record?.compactWritable!==false;
      case 'crossover':return s.classicCrossoverEditsSupported&&record?.lanWriteSupported!==false
        &&s.canReadCrossover(c.id)&&(!s.linkGroups||s.independent(c.id));
      default:return c.compactDynamicsAvailable&&((kind==='gate')===c.id.startsWith('in'))
        &&s.capabilities?.deviceVersion!=='DSP408 V0104P'&&record?.compactWritable!==false;
    }
  }
  function writeChannels(){
    const channels={};
    for(const op of ['peq','gate','compressor','input-compressor','limiter','crossover','fir-mode','route','matrix-gain']){
      const kind=['route','matrix-gain'].includes(op)?'matrix':op;
      channels[op]=ids(s.channels.filter(c=>writable(kind,c)));
    }
    return channels;
  }
  async function fetchRow(kind,id){
    let raw;
    if(kind==='input-compressor')raw=(await s.readDynamics(id,'compressor')).compressor;
    else if(kind==='peq')raw=(await s.readPeq(id)).channel;
    else if(kind==='matrix')raw=(await s.readMatrixOutput(id)).output;
    else if(kind==='crossover')raw=await s.readCrossover(id);
    else raw=(await s.readDynamics(id,kind))[kind];
    current();
    if(!raw||raw.id&&raw.id!==id)throw new Error('Channel readback unavailable.');
    return raw;
  }
  function project(kind,id,row){
    const channel=physical(id);
    if(kind==='crossover')return {channel,hp:filter(row.highPass),lp:filter(row.lowPass)};
    if(kind==='matrix'){
      const routesKnown=row.routeMask!=null||row.routedInputIds.length>0;
      return {channel,inputs:row.crosspoints.map(p=>({channel:physical(p.inputId),gain_db:p.gainDb,
        enabled:routesKnown?row.routedInputIds.includes(p.inputId):null}))};
    }
    if(kind==='peq')return {channel,global_bypass:row.globalBypass,bands:row.bands.map(b=>({
      band:b.bandIndex,type:types[b.filterType],q:b.q,frequency_hz:b.frequencyHz,gain_db:b.gainDb,bypass:b.bypass}))};
    return {channel,frequency_hz:row.frequencyHz,type:row.typeRaw,threshold_db:row.thresholdDb,attack_ms:row.attackMs,release_ms:row.releaseMs,
      hold_ms:row.holdMs,knee_db:row.kneeDb,ratio:row.ratioIndex??(row.ratioLabel?ratios.indexOf(row.ratioLabel.toUpperCase()):undefined)};
  }
  async function read(op,query={}){
    const supported=readChannels()[op]??[];
    if(op==='geq-json'){
      if(!supported.includes(query.channel))throw new Error('Input GEQ unavailable on this channel.');
      const id=query.channel.toLowerCase();
      const row=await s.settingsRequest('/channels/'+id+'/geq');
      current();
      if(row?.id!==id||!Array.isArray(row.bands))throw new Error('GEQ channel readback unavailable.');
      return {firmware:s.capabilities.deviceVersion,channel:query.channel,
        bands:row.bands.map(b=>({band:b.bandIndex,frequency_hz:b.frequencyHz,gain_db:b.gainDb}))};
    }
    const kind=({'fir-mode-json':'fir-mode','fir-json':'fir-generator','peq-json':'peq','matrix-json':'matrix','crossovers-json':'crossover'})[op]??dynamics[op];
    if(!kind||!supported.length)throw new Error('Unsupported processing operation.');
    const channels=op==='peq-json'||query.channel?[query.channel]:supported;
    const rows=[];
    for(const channel of channels){
      if(!supported.includes(channel))throw new Error('Unsupported channel.');
      const id=channel.toLowerCase();
      if(usbSupports(kind,id)){rows.push(await readUsb(kind,id));continue;}
      const row=await fetchRow(kind,id);
      previous.set(kind+':'+id,row);rows.push(project(kind,id,row));
    }
    const firmware=s.capabilities.deviceVersion;
    if(kind==='peq'||kind==='fir-mode')return {firmware,...rows[0]};
    const data={firmware,inputs:rows.filter(r=>r.channel.startsWith('In')),outputs:rows.filter(r=>r.channel.startsWith('Out'))};
    if(kind==='crossover'&&s.linkReadSupported){
      try{
        const {channels:links}=await s.readChannelLinks();current();
        const row=c=>({channel:physical(c.channelId),state:s.independent(c.channelId)?'independent':c.ownerId?'linked':'unknown',
          owner:s.independent(c.channelId)||!c.ownerId?null:physical(c.ownerId),
          members:s.independent(c.channelId)?[]:c.memberIds.map(physical)});
        data.input_links=links.filter(c=>c.channelId.startsWith('in')).map(row);
        data.output_links=links.filter(c=>c.channelId.startsWith('out')).map(row);
      }catch{current();}
    }
    return data;
  }
  async function write(op,id,b) {
    const kind=['route','matrix-gain'].includes(op)?'matrix':op;
    if(usbSupports(kind,id))return writeUsb(kind,id,b);
    const selected=previous.get(kind+':'+id);
    if(!selected)throw differed();
    const before=await fetchRow(kind,id);
    if(JSON.stringify(project(kind,id,selected))!==JSON.stringify(project(kind,id,before)))throw differed();
    const value=b.value,num=key=>Number(b[key]);
    if(kind==='crossover'){
      if(!['hp','lp'].includes(value)||!before.lanWriteSupported)throw differed();
      await s.readChannelLinks();current();if(!s.independent(id))throw differed();
      const match=/^(bw|lr|bs)(6|12|18|24|30|36|42|48)$/.exec(b.arg2);
      if(!match&&b.arg2!=='bypass')throw new Error('Invalid crossover mode.');
      await s.writeCrossover(id,value,{hz:num('arg1'),bypass:!match,slope:match?match[1].toUpperCase()+' -'+match[2]:null});
    }else if(kind==='peq'){
      if(!before.compactBandWritable)throw differed();
      const type=Object.keys(types).find(k=>types[k]===b.arg4);
      if(!type||!before.bands.some(band=>band.bandIndex===Number(value)))throw new Error('Invalid EQ band.');
      await s.writePeq(id,before.input,Number(value),{hz:num('arg1'),q:num('arg2'),gainDb:typedDb(b.arg3,'peq',-12,12),type,bypass:b.arg5==='on'});
    }else if(kind==='matrix'){
      if(!before.compactWritable)throw differed();
      if(op==='route')await s.writeMatrixRoutes(id,value==='off'?[]:value.toLowerCase().split('+'));
      else await s.writeMatrixGain(id,value.toLowerCase(),typedDb(b.arg1,'matrix',-60,0));
    }else{
      if(!before.compactWritable)throw differed();
      const body={thresholdDb:typedDb(value,'threshold',-90,kind==='gate'?0:20)};
      if(kind==='gate')Object.assign(body,{attackMs:num('arg1'),releaseMs:num('arg2'),holdMs:num('arg3')});
      else if(kind==='compressor')Object.assign(body,{ratio:ratios[num('arg1')],attackMs:num('arg2'),releaseMs:num('arg3'),kneeDb:typedDb(b.arg4,'knee',0,12)});
      else Object.assign(body,{attackMs:num('arg1'),releaseMs:num('arg2'),kneeDb:typedDb(b.arg3,'limiter-knee',0,12)});
      await s.writeDynamics(id,kind,body);
    }
    current();
    const after=await fetchRow(kind,id);previous.set(kind+':'+id,after);
    return {ok:true,outcome:'verified',readback:project(kind,id,after)};
  }
  return {readChannels,writeChannels,read,write,clear:()=>previous.clear()};
}

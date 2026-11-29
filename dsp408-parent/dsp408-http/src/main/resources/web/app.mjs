import { DspSession, LiveUpdates, fieldView, meterReading, gainValueAt, nextGainValue } from './model.mjs';
import { installTestTonePanel } from './test-tone.mjs';

const session=new DspSession();
const $=id=>document.getElementById(id);
const cards=new Map(), drafts=new Map(), baselines=new Map();
let structure='',filter='all',restoreFocus=null;
const updates=new LiveUpdates(session);
const renderTestTone=installTestTonePanel($('test-tone'),session);
const renderLinkGroups=installLinkGroups($('channel-links'));
const names={gain:'Gain',mute:'Mute',phase:'Phase',delay:'Delay'};
const text=(element,value)=>{if(element.textContent!==String(value))element.textContent=String(value);};
const format=(value,digits=1)=>typeof value==='number'&&Number.isFinite(value)?value.toFixed(digits).replace('-','−'):'—';
const failure=error=>{if(!session.notice)session.notice={tone:'error',message:error.message};render();};

function installLinkGroups(panel) {
  const button=panel.querySelector('button'),status=panel.querySelector('[role="status"]');
  const table=panel.querySelector('table'),body=table.tBodies[0];
  let connection=null,attempt=0;
  const clear=()=>{
    table.hidden=true;
    body.replaceChildren();
    text(status,'');
  };
  const reset=()=>{
    attempt++;
    button.disabled=false;
    clear();
  };
  const name=id=>session.channel(id)?.displayName??id;
  const read=async()=>{
    if(panel.hidden||!panel.open||button.disabled)return;
    const revision=++attempt;
    button.disabled=true;
    clear();
    text(status,'Reading link groups…');
    try {
      const {channels}=await session.readChannelLinks();
      if(revision!==attempt)return;
      const rows=channels.map(({channelId,ownerId,memberIds})=>{
        const row=document.createElement('tr');
        const members=!ownerId?'Unknown':memberIds.length===1?'Independent':memberIds.map(name).join(', ');
        for(const value of [name(channelId),ownerId?name(ownerId):'—',members])text(row.insertCell(),value);
        return row;
      });
      body.replaceChildren(...rows);
      table.hidden=false;
      text(status,'');
    } catch {
      if(revision===attempt)text(status,'Link groups could not be read');
    } finally {
      if(revision===attempt)button.disabled=false;
    }
  };
  panel.addEventListener('toggle',()=>{if(panel.open)void read();else reset();});
  button.addEventListener('click',read);
  return ()=>{
    const firmware=session.capabilities?.deviceVersion;
    const available=session.connected&&session.snapshotHealthy
      &&['DSP408 V0104','FIR408 V0113P','FIR408 V0115P'].includes(firmware);
    const current=available?`${session.generation}:${session.deviceId}:${session.instanceId}`:null;
    panel.hidden=!available;
    if(current!==connection){
      connection=current;
      panel.open=false;
      reset();
    }
  };
}

function installCrossoverReadback(card,id) {
  const panel=card.querySelector('.crossover-readback');
  const highPass=panel.querySelector('.crossover-hp'),lowPass=panel.querySelector('.crossover-lp');
  const refresh=panel.querySelector('.crossover-refresh'),status=panel.querySelector('.crossover-status');
  const describe=filter=>filter
    ?`${format(filter.frequencyHz)} Hz · ${filter.bypass?'Bypass':filter.slope}`
    :'Unknown';
  const show=record=>{
    text(highPass,describe(record?.highPass));
    text(lowPass,describe(record?.lowPass));
  };
  const read=async()=>{
    if(refresh.disabled||panel.hidden||!panel.open)return;
    const device=session.deviceId,instance=session.instanceId;
    const current=()=>card.isConnected&&!panel.hidden&&panel.open
      &&session.deviceId===device&&session.instanceId===instance;
    refresh.disabled=true;
    show(null);
    text(status,'Reading crossover…');
    try {
      const record=await session.readCrossover(id,device);
      if(current()) {
        show(record);
        text(status,'');
      }
    } catch(error) {
      if(current())text(status,error.message);
    } finally {refresh.disabled=false;}
  };
  panel.addEventListener('toggle',()=>{if(panel.open)void read();});
  refresh.addEventListener('click',read);
  show(null);
}

function installDynamicsEditor(card, id, isInput) {
  const editor=card.querySelector('.dynamics-editor');
  const picker=editor.querySelector('.dynamics-picker select');
  const refresh=editor.querySelector('.dynamics-refresh');
  const status=editor.querySelector('.dynamics-status');
  const state=editor.querySelector('.dynamics-state');
  const form=editor.querySelector('.dynamics-form');
  const fields=form.querySelector('fieldset');
  const names={gate:'Gate',compressor:'Compressor',limiter:'Limiter'};
  const shared=['thresholdDb','attackMs','releaseMs'];
  const controls={gate:[...shared,'holdMs'],compressor:[...shared,'kneeDb','ratio'],limiter:[...shared,'kneeDb']};
  const ratios=['1:1.0','1:1.1','1:1.3','1:1.5','1:1.7','1:2.0','1:2.5','1:3.0',
    '1:3.5','1:4.0','1:5.0','1:6.0','1:8.0','1:10','1:20','LIMIT'];
  picker.replaceChildren(...(isInput?['gate']:['compressor','limiter']).map(kind=>new Option(names[kind],kind)));
  picker.closest('label').hidden=isInput;
  form.elements.ratio.replaceChildren(new Option('Choose ratio',''),...ratios.map(value=>new Option(value,value)));
  let row=null,busy=false;
  const current=(device,kind)=>card.isConnected&&!editor.hidden&&session.connected&&session.snapshotHealthy
    &&session.deviceId===device&&picker.value===kind;
  const storedValue=(settings,name)=>name==='ratio'?settings?.ratioLabel?.toUpperCase():settings?.[name];
  const revision=(settings,kind)=>JSON.stringify(controls[kind].map(name=>storedValue(settings,name)));
  const setBusy=value=>{
    busy=value;
    picker.disabled=refresh.disabled=value;
    fields.disabled=value||row?.compactWritable!==true;
  };
  const show=(settings,kind,message='')=>{
    row=settings;
    form.hidden=!row;
    form.elements.thresholdDb.max=kind==='gate'?0:20;
    for(const input of form.querySelectorAll('input,select')) {
      const active=controls[kind].includes(input.name);
      input.disabled=input.closest('label').hidden=!active;
      input.value=active?storedValue(row,input.name)??'':'';
    }
    const bypass=kind==='compressor'?storedValue(row,'ratio'):row?.thresholdDb;
    text(state,bypass==null?'':`Stored bypass ${bypass==={gate:-90,compressor:'1:1.0',limiter:20}[kind]?'on':'off'}`);
    text(status,row?.compactWritable===false?'Stored dynamics settings cannot be edited.':message);
  };
  const read=async()=>{
    const device=session.deviceId,kind=picker.value;
    if(busy||!current(device,kind))return;
    setBusy(true);text(status,'Reading dynamics…');
    try {
      const result=await session.readDynamics(id,kind,device);
      if(current(device,kind))show(result[kind],kind);
    } catch(error) {
      if(current(device,kind))show(null,kind,error.message);
    } finally {setBusy(false);}
  };
  editor.addEventListener('toggle',()=>{if(editor.open)void read();});
  picker.addEventListener('change',read);
  refresh.addEventListener('click',read);
  form.addEventListener('submit',async event=>{
    event.preventDefault();
    const device=session.deviceId,kind=picker.value;
    if(busy||!current(device,kind)||row?.compactWritable!==true||!form.reportValidity())return;
    const values=Object.fromEntries(controls[kind].map(name=>[name,
      name==='ratio'?form.elements[name].value:form.elements[name].valueAsNumber]));
    setBusy(true);text(status,'Writing and checking dynamics…');
    try {
      const previous=await session.readDynamics(id,kind,device);
      if(!current(device,kind))return;
      if(previous[kind]?.compactWritable!==true||revision(previous[kind],kind)!==revision(row,kind)) {
        show(previous[kind],kind,'Dynamics settings changed. Review the current values.');
        return;
      }
      await session.writeDynamics(id,kind,values,device);
      const result=await session.readDynamics(id,kind,device);
      if(current(device,kind))show(result[kind],kind,`${names[kind]} read back from DSP`);
    } catch(error) {
      if(current(device,kind))show(null,kind,`Confirmation unavailable. ${error.message}`);
    } finally {setBusy(false);}
  });
}

function installMatrixEditor(card, id) {
  const editor=card.querySelector('.matrix-editor');
  const status=editor.querySelector('.matrix-status');
  const refresh=editor.querySelector('.matrix-refresh');
  const routes=editor.querySelector('.matrix-routes');
  const mix=editor.querySelector('.matrix-gain');
  const {source,db}=mix.elements;
  const fields=editor.querySelectorAll('fieldset');
  let row=null,busy=false;
  const current=device=>card.isConnected&&!editor.hidden&&session.connected&&session.snapshotHealthy&&session.deviceId===device;
  const revision=output=>JSON.stringify([output?.routeMask,output?.crosspoints.map(item=>item.gainDb)]);
  const showGain=()=>{db.value=row?.crosspoints.find(item=>item.inputId===source.value)?.gainDb??'';};
  const setBusy=value=>{
    busy=value;
    refresh.disabled=value;
    fields.forEach(field=>field.disabled=value||row?.compactWritable!==true);
  };
  const show=(output,message='')=>{
    row=output;
    routes.hidden=mix.hidden=!row;
    for(const input of ['ina','inb'])routes.elements[input].checked=row?.routedInputIds.includes(input)===true;
    showGain();
    text(status,row?.compactWritable===false?'Stored routing settings cannot be edited.':message);
  };
  const read=async()=>{
    const device=session.deviceId;
    if(busy||!current(device))return;
    setBusy(true);text(status,'Reading routing…');
    try {
      const {output}=await session.readMatrixOutput(id,device);
      if(current(device))show(output);
    } catch(error) {
      if(current(device))show(null,error.message);
    } finally {setBusy(false);}
  };
  const apply=async(write,message)=>{
    const device=session.deviceId;
    if(busy||!current(device)||row?.compactWritable!==true)return;
    setBusy(true);text(status,'Writing and checking routing…');
    try {
      const {output}=await session.readMatrixOutput(id,device);
      if(!current(device))return;
      if(output?.compactWritable!==true||revision(output)!==revision(row)) {
        show(output,'Routing settings changed. Review the current values.');
        return;
      }
      await write(device);
      const result=await session.readMatrixOutput(id,device);
      if(current(device))show(result.output,message);
    } catch(error) {
      if(current(device))show(null,`Confirmation unavailable. ${error.message}`);
    } finally {setBusy(false);}
  };
  editor.addEventListener('toggle',()=>{if(editor.open)void read();});
  refresh.addEventListener('click',read);
  source.addEventListener('change',showGain);
  routes.addEventListener('submit',event=>{
    event.preventDefault();
    const inputs=['ina','inb'].filter(input=>routes.elements[input].checked);
    void apply(device=>session.writeMatrixRoutes(id,inputs,device),'Routes read back from DSP');
  });
  mix.addEventListener('submit',event=>{
    event.preventDefault();
    const input=source.value,value=db.valueAsNumber;
    if(mix.reportValidity())void apply(device=>session.writeMatrixGain(id,input,value,device),'Mix gain read back from DSP');
  });
}

function installPeqEditor(card, id) {
  const editor=card.querySelector('.peq-editor');
  const status=editor.querySelector('.peq-status');
  const global=editor.querySelector('.peq-global');
  const picker=editor.querySelector('[name="band"]');
  const refresh=editor.querySelector('.peq-refresh');
  const form=editor.querySelector('.peq-form');
  const fields=form.querySelector('fieldset');
  const {type,hz,q,gainDb,bypass}=form.elements;
  const types=['Peak','Low Shelf','High Shelf','LP -6dB','LP -12dB','HP -6dB','HP -12dB','All Pass 1','All Pass 2'];
  type.replaceChildren(new Option('Choose type',''),...types.map(value=>new Option(value,value)));
  let data=null,busy=false;
  const current=()=>card.isConnected&&!editor.hidden&&session.connected&&session.snapshotHealthy;
  const setBusy=value=>{
    busy=value;
    refresh.disabled=value;
    picker.disabled=value||!data;
    fields.disabled=value||data?.compactBandWritable!==true;
  };
  const showBand=()=>{
    const band=data?.bands.find(item=>item.bandIndex===Number(picker.value));
    form.hidden=!band;
    if(!band)return;
    type.value=band.filterType??'';hz.value=band.frequencyHz??'';q.value=band.q??'';
    gainDb.value=band.gainDb??'';bypass.checked=band.bypass===true;
  };
  const load=async(device, message='')=>{
    const {channel}=await session.readPeq(id,device);
    if(!current()||session.deviceId!==device)return;
    const selected=picker.value;
    data=channel;
    picker.replaceChildren(...data.bands.map(item=>new Option(String(item.bandIndex),String(item.bandIndex))));
    if(data.bands.some(item=>String(item.bandIndex)===selected))picker.value=selected;
    text(global,data.globalBypass===true?'Channel-wide bypass on':
      data.globalBypass===false?'Channel-wide bypass off':'Channel-wide bypass unknown');
    text(status,data.compactBandWritable===true?message:'Linked channel · band edits unavailable');
    showBand();
  };
  const read=async()=>{
    if(busy||!current())return;
    setBusy(true);text(status,'Reading PEQ bands…');
    try {await load(session.deviceId);}
    catch(error){data=null;showBand();text(status,error.message);}
    finally {setBusy(false);}
  };
  editor.addEventListener('toggle',()=>{if(editor.open)void read();});
  refresh.addEventListener('click',()=>void read());
  picker.addEventListener('change',showBand);
  form.addEventListener('submit',async event=>{
    event.preventDefault();
    if(busy||!current()||data?.compactBandWritable!==true||!form.reportValidity())return;
    const device=session.deviceId;
    const band=Number(picker.value);
    const body={type:type.value,hz:hz.valueAsNumber,q:q.valueAsNumber,gainDb:gainDb.valueAsNumber,bypass:bypass.checked};
    setBusy(true);text(status,'Writing and checking PEQ band…');
    try {
      await session.writePeq(id,data.input,band,body,device);
      await load(device,'Band read back from DSP');
    } catch(error) {
      data=null;showBand();text(status,`Band confirmation unavailable. ${error.message}`);
    } finally {setBusy(false);}
  });
}

function ensureCards() {
  const channels=session.capabilities?.channels||[];
  const key=`${session.generation}:${channels.map(c=>c.id).join('|')}`;
  if(key===structure)return;
  structure=key;cards.clear();drafts.clear();baselines.clear();$('channels').replaceChildren();
  for(const [kind,title] of [['inputs','INPUTS'],['outputs','OUTPUTS']]) {
    const group=document.createElement('section');group.className='channel-group';group.dataset.group=kind;
    const heading=document.createElement('div');heading.className='group-header';
    const h2=document.createElement('h2');h2.textContent=title;const count=document.createElement('span');count.className='count';
    heading.append(h2,count);const grid=document.createElement('div');grid.className='channel-grid';
    const selected=channels.filter(c=>(c.index<4?'inputs':'outputs')===kind);count.textContent=selected.length;
    for(const channel of selected) {
      const card=$('channel-template').content.firstElementChild.cloneNode(true);card.dataset.channel=channel.id;
      const control=(selector)=>card.querySelector(selector);
      const name=channel.displayName||channel.id;const suffix=encodeURIComponent(channel.id);
      text(control('.channel-name'),name);text(control('.channel-index'),String(channel.index+1).padStart(2,'0'));
      text(control('.channel-kind'),kind==='inputs'?'IN':'OUT');
      const range=control('.gain-slider');range.id=`gain-${suffix}`;range.setAttribute('aria-label',`${name} gain`);control('.gain-label').htmlFor=range.id;
      const delay=control('.delay-input');delay.id=`delay-${suffix}`;delay.setAttribute('aria-label',`${name} delay in milliseconds`);control('.delay-label').htmlFor=delay.id;
      control('.level-meter').setAttribute('aria-label',`${name} level`);
      control('.mute-toggle').setAttribute('aria-label',`${name} mute`);control('.phase-toggle').setAttribute('aria-label',`${name} phase inversion`);
      control('.delay-apply').setAttribute('aria-label',`Apply ${name} delay`);
      const draft=(parameter,value)=>{
        const key=`${channel.id}:${parameter}`;
        if(!drafts.has(key))drafts.set(key,{baseline:baselines.has(key)?baselines.get(key):fieldView(session.channel(channel.id),parameter).value,value});
        return drafts.get(key);
      };
      for(const [input,parameter] of [[range,'gain'],[delay,'delay']]) {
        input.addEventListener('focus',()=>baselines.set(`${channel.id}:${parameter}`,fieldView(session.channel(channel.id),parameter).value));
        input.addEventListener('blur',()=>{if(!drafts.has(`${channel.id}:${parameter}`))baselines.delete(`${channel.id}:${parameter}`);});
      }
      range.addEventListener('input',()=>{
        try {
          const value=gainValueAt(Number(range.value),session.capability(channel.id,'gain'));
          range.value=value;draft('gain',value).value=value;renderCard(channel.id);
        } catch(error){failure(error);}
      });
      range.addEventListener('keydown',event=>{
        if(!['ArrowRight','ArrowUp','ArrowLeft','ArrowDown','PageUp','PageDown','Home','End'].includes(event.key))return;
        event.preventDefault();if(!session.canControl(channel.id,'gain'))return;
        const capability=session.capability(channel.id,'gain');
        let value=Number(range.value);
        if(event.key==='Home')value=capability.minimum;
        else if(event.key==='End')value=capability.maximum;
        else {
          const direction=['ArrowRight','ArrowUp','PageUp'].includes(event.key)?1:-1;
          for(let step=0;step<(event.key.startsWith('Page')?10:1);step++)value=nextGainValue(value,direction,capability);
        }
        if(value===Number(range.value))return;
        range.value=value;range.dispatchEvent(new Event('input',{bubbles:true}));range.dispatchEvent(new Event('change',{bubbles:true}));
      });
      range.addEventListener('change',()=>{
        const value=gainValueAt(Number(range.value),session.capability(channel.id,'gain'));range.value=value;
        const edit=draft('gain',value);edit.value=value;
        void submit(channel.id,'gain',edit.value,edit.baseline);
      });
      delay.addEventListener('input',()=>{draft('delay',delay.value).value=delay.value;});
      control('.delay-form').addEventListener('submit',event=>{
        event.preventDefault();const edit=draft('delay',delay.value);
        void submit(channel.id,'delay',delay.valueAsNumber,edit.baseline);
      });
      for(const parameter of ['mute','phase'])control(`.${parameter}-toggle`).addEventListener('click',()=>{
        const baseline=fieldView(session.channel(channel.id),parameter).value;
        void submit(channel.id,parameter,!baseline,baseline);
      });
      installPeqEditor(card,channel.id);
      if(kind==='outputs')installMatrixEditor(card,channel.id);
      installCrossoverReadback(card,channel.id);
      installDynamicsEditor(card,channel.id,kind==='inputs');
      cards.set(channel.id,card);grid.append(card);
    }
    if(selected.length){group.append(heading,grid);$('channels').append(group);}
  }
}

function renderCard(id) {
  const card=cards.get(id);if(!card)return;
  const channel=session.channel(id);const query=selector=>card.querySelector(selector);
  const pending=session.pending?.channelId===id&&session.pending.deviceId===session.deviceId;
  card.classList.toggle('pending',pending);card.setAttribute('aria-busy',String(pending));
  const level=meterReading(session.meters?{...session.meters,deviceVersion:session.capabilities?.deviceVersion??session.meters.deviceVersion,
    connected:session.connected&&session.serverReachable&&session.snapshotHealthy}:null,id);
  card.classList.toggle('meter-stale',!level.fresh);
  query('.level-meter').value=level.value??-60;
  text(query('.meter-number'),`${format(level.value)} ${level.editorScale?'dB (editor)':'dB'}`);
  const indicators=[level.clip&&'Clipping',level.compressing&&'Compressor active',
    level.panelLimit===true?'LIMIT':level.panelLimit===undefined&&level.limiting&&'Limiter active'].filter(Boolean);
  const unknown=[level.fresh&&level.clip===null&&'CLIP unknown',
    level.fresh&&id.startsWith('out')&&level.panelLimit===null&&'LIMIT unknown'].filter(Boolean);
  text(query('.meter-state'),[...indicators,...unknown].join(' · ') ||
    (level.fresh?'Live level':level.value===null?'Awaiting confirmed level':'Last reading · stale'));
  query('.meter-state').classList.toggle('hot',indicators.length>0);
  const meterOnly=session.cache.phase==='METER_ONLY';
  query('.gain-section').hidden=meterOnly&&!session.capability(id,'gain')?.writable;
  query('.switches').hidden=meterOnly&&!session.capability(id,'mute')?.writable;
  query('.delay-form').hidden=meterOnly&&!session.capability(id,'delay')?.writable;
  query('.card-feedback').hidden=meterOnly&&!session.compactControls;
  query('.phase-toggle').hidden=meterOnly;
  const peq=query('.peq-editor');
  peq.hidden=channel?.compactPeqAvailable!==true||!session.connected||!session.snapshotHealthy;
  if(peq.hidden)peq.open=false;
  const matrix=query('.matrix-editor');
  matrix.hidden=channel?.compactMatrixAvailable!==true||!session.connected||!session.snapshotHealthy;
  if(matrix.hidden)matrix.open=false;
  const crossover=query('.crossover-readback');
  const firmware=session.capabilities?.deviceVersion;
  crossover.hidden=!(firmware==='DSP408 V0104'||firmware==='DSP408 V0104P')
    ||!session.connected||!session.snapshotHealthy;
  if(crossover.hidden)crossover.open=false;
  const dynamics=query('.dynamics-editor');
  dynamics.hidden=channel?.compactDynamicsAvailable!==true||!session.connected||!session.snapshotHealthy;
  if(dynamics.hidden)dynamics.open=false;
  const gain=fieldView(channel,'gain'),gainDraft=drafts.get(`${id}:gain`);
  const range=query('.gain-slider'),gainCap=session.capability(id,'gain');
  range.disabled=!session.canControl(id,'gain');range.min=gainCap?.minimum??-60;range.max=gainCap?.maximum??12;
  if(gainDraft)range.value=gainDraft.value;else range.value=gain.value??range.min;
  const displayed=gainDraft?gainDraft.value:gain.value;
  text(query('.gain-value'),`${format(displayed)} dB`);
  range.setAttribute('aria-valuetext',`${format(displayed)} decibels`);
  text(query('.gain-evidence'),pending&&session.pending.parameter==='gain'?'Sending…':gainDraft?'Preview':gain.confirmed?'Read back':gain.value===null?'Unknown':'Unconfirmed');
  for(const parameter of ['mute','phase']) {
    const field=fieldView(channel,parameter),button=query(`.${parameter}-toggle`),cap=session.capability(id,parameter);
    button.disabled=!session.canControl(id,parameter);button.setAttribute('aria-pressed',String(field.value===true));
    text(button,parameter==='mute'?(field.value===true?'Muted':field.value===false?'Mute':'Set mute'):`Phase ${field.value===null?'—':field.value?'180°':'0°'}`);
    button.title=session.verifyChanges?(cap?.readbackSupported?'Write and verify from the device.':'No confirmed readback mapping is available.'):'Wait for the device ACK without an extra readback.';
  }
  const delay=query('.delay-input'),delayField=fieldView(channel,'delay'),delayCap=session.capability(id,'delay');
  const delayDraft=drafts.get(`${id}:delay`);
  delay.disabled=!session.canControl(id,'delay');query('.delay-apply').disabled=delay.disabled;
  delay.min=delayCap?.minimum??0;delay.max=delayCap?.maximum??680;
  if(delayDraft){if(document.activeElement!==delay)delay.value=delayDraft.value;}
  else if(document.activeElement!==delay)delay.value=delayField.value===null?'':Number(delayField.value.toFixed(4));
  let message,tone='';
  const outcome=session.lastResult;
  if(pending)message=`${names[session.pending.parameter]} · waiting for device response…`;
  else if(session.conflict?.channelId===id){message=`${names[session.conflict.parameter]} conflict · draft ${format(session.conflict.value)} · current ${format(session.conflict.current)} · review before sending`;tone='error';}
  else if(outcome?.channelId===id) {
    message=`${names[outcome.parameter]} · ${{VERIFIED:'read back',ACKNOWLEDGED:'ACK received',REJECTED:'not sent',UNCERTAIN:'outcome unknown'}[outcome.status]}`;
    if(outcome.status==='VERIFIED'||outcome.status==='ACKNOWLEDGED')message+=` · ${typeof outcome.normalizedValue==='boolean'?(outcome.normalizedValue?'on':'off'):format(outcome.normalizedValue,outcome.parameter==='delay'?3:1)}`;
    tone=outcome.status==='VERIFIED'?'success':outcome.status==='UNCERTAIN'||outcome.status==='REJECTED'?'error':'';
  } else if(gainDraft)message='Gain preview · release to send';
  else if(!session.connected)message='Connect the device to enable controls';
  else if(!session.capabilities?.firmwareRecognized&&!session.compactControls)message='Firmware profile is not recognized';
  else if(session.uncertain){message='Refresh required before another write';tone='error';}
  else if(session.requiresVerification&&!Object.keys(names).some(parameter=>session.capability(id,parameter)?.writable))message='USB monitoring only';
  else message=session.verifyChanges?'Readback verification enabled':'Fast control · ACK response';
  const feedback=query('.card-feedback');text(feedback,message);feedback.className=`card-feedback ${tone}`;
}

function render() {
  const meterOnly=session.cache.phase==='METER_ONLY';
  const classicReadback=meterOnly&&session.capabilities?.deviceVersion==='DSP408 V0104P';
  const selector=$('device-select');
  const optionsKey=JSON.stringify(session.devices.map(d=>[d.id,d.transport,d.defaultDevice]));
  if(selector.dataset.options!==optionsKey) {
    selector.replaceChildren(...session.devices.map(device=>{const option=document.createElement('option');option.value=device.id;option.textContent=device.id+(device.transport==='usb'?' · USB':'')+(device.defaultDevice?' · Default':'');return option;}));
    selector.dataset.options=optionsKey;
  }
  selector.value=session.deviceId||'';selector.disabled=!session.devices.length||!!session.pending||session.actionBusy;
  const device=session.selectedDevice;
  const address=device?.transport==='usb'?`USB · ${device.usbDevice||'Automatic selection'}`:device?`${device.ip}:${device.port}`:'No device selected';
  text($('device-address'),address);
  $('usb-registration').hidden=session.registryMode!=='managed';
  $('usb-fields').disabled=!session.serverReachable||session.actionBusy||!!session.pending;
  text($('server-status'),session.serverReachable?'Server online':session.devices.length?'Server unreachable':'Finding server');
  $('server-status').className=`connection-pill ${session.serverReachable?'online':'offline'}`;
  text($('live-status'),({live:'Live updates',connecting:'Connecting live updates…',reconnecting:'Reconnecting · controls paused',paused:'Updates paused',fallback:'Polling compatibility',idle:'Waiting for updates'})[session.streamStatus]);
  $('live-status').className=`live-status ${session.streamStatus}`;
  text($('device-status'),session.actionBusy?'Working…':session.connected?'Connected':'Disconnected');
  $('device-status').className=session.connected?'ready':'';
  text($('firmware'),session.capabilities?.deviceVersion||'Not identified');
  text($('snapshot-status'),meterOnly?(session.compactControls?'Live controls':classicReadback?'Read-only settings':'Read-only meters'):session.cache.phase==='READY'?'Ready':session.cache.phase==='STALE'?'Changed':session.cache.phase.toLowerCase());
  $('snapshot-status').className=session.cache.ready?'ready':'stale';
  const connection=$('connection-button');text(connection,session.actionBusy?'Please wait…':session.connected?(session.uncertain&&session.compactLanProfile?'Reconnect':'Disconnect'):'Connect');
  connection.disabled=!device||!session.serverReachable||session.actionBusy||!!session.pending;
  connection.classList.toggle('disconnect',session.connected);
  $('refresh-button').disabled=meterOnly||!session.connected||!session.serverReachable||session.actionBusy||!!session.pending;
  $('verify-changes').closest('details').hidden=meterOnly;
  $('verify-changes').checked=session.verifyChanges;
  $('verify-changes').disabled=session.requiresVerification||!!session.pending||session.actionBusy;
  text($('verification-description'),session.requiresVerification
    ?'USB changes require a fresh readback. Available controls depend on the firmware and Controller host.'
    :'TCP changes can use the device ACK. Enable readback to verify each change. Controls without a confirmed mapping will be disabled.');
  let notice=session.error?{tone:'error',message:session.error}:session.notice;
  if(session.uncertain)notice={tone:'error',message:session.compactLanProfile?'Write outcome uncertain. Reconnect before another edit.':'Write outcome uncertain. Reconnect if disconnected, then Refresh before changing another value.'};
  if(!notice&&meterOnly)notice={tone:'notice',message:session.compactControls?'Gain, mute and delay changes are verified by the DSP.':classicReadback?'Live meters and stored settings are available in read-only mode.':'Live meters in read-only mode.'};
  if(!notice&&session.connected&&session.capabilities&&!session.capabilities.firmwareRecognized)notice={tone:'notice',message:'This firmware profile is not recognized. Monitoring is available; controls are disabled.'};
  $('notice').hidden=!notice;if(notice){text($('notice'),notice.message);$('notice').className=`notice ${notice.tone}`;}
  $('cache-note').hidden=session.cache.phase!=='STALE';
  text($('cache-note'),'Changes do not wait for a full synchronization. Refresh reads all device settings only when you request it.');
  renderTestTone();
  renderLinkGroups();
  ensureCards();for(const id of cards.keys())renderCard(id);
  for(const group of $('channels').children)group.hidden=filter!=='all'&&group.dataset.group!==filter;
  text($('channel-count'),cards.size||'—');
  const empty=cards.size===0; $('empty-state').hidden=!empty;
  if(empty) {
    text($('empty-title'),session.error?'Server unavailable':session.devices.length?'Reading processor state':'No processors available');
    text($('empty-description'),session.error?'Check that this browser can reach your DSP server, then retry.':session.devices.length?'Waiting for the server’s channel and capability information.':'Configured processors will appear here. The page never connects a device automatically.');
  }
  $('retry-button').hidden=!session.error;
  if(session.error&&!empty) {
    $('cache-note').hidden=false;text($('cache-note'),'Controls are paused until the server is reachable again. Displayed readings may be old.');
  }
  const timing=session.lastInteractionTiming;
  text($('timing-status'),timing?`Last change: ${Math.round(timing.totalMs)} ms${timing.backendMs===null?'':` · server ${Math.round(timing.backendMs)} ms`}`:'');
  $('timing-status').title='Total includes browser, network and response handling. Server time includes queueing and the DSP; their difference is not a pure Wi-Fi measurement.';
  if(restoreFocus) {
    if(restoreFocus.generation!==session.generation||document.activeElement!==document.body)restoreFocus=null;
    else if(restoreFocus.element.isConnected&&!restoreFocus.element.disabled){restoreFocus.element.focus({preventScroll:true});restoreFocus=null;}
  }
  text($('footer-status'),session.connected?`${session.deviceId} · ${cards.size} channels · local network`:'Local network · device disconnected');
}

async function submit(id,parameter,value,baseline) {
  const focused=document.activeElement,generation=session.generation;
  try {await session.write(id,parameter,value,baseline);}catch(error){failure(error);}
  finally{
    drafts.delete(`${id}:${parameter}`);baselines.delete(`${id}:${parameter}`);
    if(generation===session.generation&&document.activeElement===document.body&&focused?.isConnected)restoreFocus={element:focused,generation};
    render();
    if(generation===session.generation&&document.activeElement===document.body&&focused?.isConnected&&!focused.disabled)focused.focus({preventScroll:true});
  }
}
$('device-select').addEventListener('change',()=>session.selectDevice($('device-select').value));
$('usb-form').addEventListener('submit',async event=>{
  event.preventDefault();
  const feedback=$('usb-result');
  text(feedback,'');feedback.className='';
  try {
    const id=await session.registerUsb($('usb-id').value,$('usb-selector').value);
    event.target.reset();
    text(feedback,`Registered ${id}.`);
  } catch(error) {text(feedback,error.message);feedback.className='error';}
});
$('connection-button').addEventListener('click',()=>{void session.connection(session.connected?(session.uncertain&&session.compactLanProfile?'reconnect':'disconnect'):'connect').catch(failure);});
$('refresh-button').addEventListener('click',()=>{void session.refreshDevice().catch(failure);});
$('verify-changes').addEventListener('change',()=>session.setVerification($('verify-changes').checked));
function startUpdates(){updates.start();void session.loadRegistry();}
$('retry-button').addEventListener('click',startUpdates);
for(const button of document.querySelectorAll('[data-filter]'))button.addEventListener('click',()=>{
  filter=button.dataset.filter;for(const tab of document.querySelectorAll('[data-filter]'))tab.setAttribute('aria-pressed',String(tab===button));render();
});
document.addEventListener('visibilitychange',()=>{if(document.hidden)updates.stop();else startUpdates();});
window.addEventListener('pagehide',()=>updates.stop());
window.addEventListener('pageshow',event=>{if(event.persisted)startUpdates();});
session.subscribe(render);render();startUpdates();

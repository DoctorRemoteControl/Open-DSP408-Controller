import { msg, word, text as show, option, translate, diagnostic, validationHint } from './i18n.mjs';

const slopes=['BW -6','BS -6','BW -12','BS -12','LR -12','BW -18','BS -18','BW -24','BS -24','LR -24',
  'BW -30','BS -30','BW -36','BS -36','LR -36','BW -42','BS -42','BW -48','BS -48','LR -48'];
const minHz=1000/1.023373891996775**170;
const describe=pass=>pass&&Number.isFinite(pass.frequencyHz)
  ?`${pass.frequencyHz.toFixed(1)} Hz · ${pass.bypass?'Bypass':pass.slope}`:'Unknown';
const version=record=>JSON.stringify([record?.highPass,record?.lowPass]);

export function describeLink(session,id) {
  const row=session.linkFor(id);
  if(!row?.ownerId||!row.memberIds?.length)return word('Link membership unknown');
  if(session.independent(id))return word('Independent');
  const label=channel=>session.channel(channel)?.displayName??channel;
  return msg`Linked · owner ${label(row.ownerId)} · ${row.memberIds.map(label).join(', ')}`;
}

export function installCrossover(card,id,session) {
  const panel=card.querySelector('.crossover-readback'),form=panel.querySelector('form');
  const {pass,hz,slope,bypass}=form.elements;
  const fields=form.querySelector('fieldset'),refresh=panel.querySelector('.crossover-refresh');
  const status=panel.querySelector('.crossover-status'),lock=panel.querySelector('.crossover-lock');
  const summary=panel.querySelector('.crossover-heading');
  slope.replaceChildren(option('Select slope',''),...slopes.map(value=>new Option(value,value)));
  hz.min=String(minHz);
  let record=null,busy=false,context=null,operation=0;
  const live=token=>token===operation && context===session.crossoverContext && card.isConnected && panel.open && !panel.hidden;
  const canEdit=()=>session.classicCrossoverEditsSupported
    && record?.lanWriteSupported===true && !!record.highPass && !!record.lowPass;
  const controls=()=>{
    const editable=canEdit();
    form.hidden=!editable;
    fields.disabled=busy||!editable||!session.independent(id)||session.uncertain||session.actionBusy||!!session.pending;
    refresh.disabled=busy;
    slope.disabled=bypass.checked;slope.required=!bypass.checked;
    const readonly=!session.classicCrossoverEditsSupported||record&&!editable;
    show(summary,readonly?'Crossover (read-only)':'Crossover');
    show(lock,editable&&!session.independent(id)?msg`${describeLink(session,id)} · edits locked`:'');
  };
  const selectPass=()=>{
    const filter=record?.[pass.value==='hp'?'highPass':'lowPass'];
    hz.value=filter?.frequencyHz??'';slope.value=filter?.slope??'';bypass.checked=filter?.bypass===true;
    controls();
  };
  const display=(data,message='')=>{
    record=data;show(panel.querySelector('.crossover-hp'),describe(data?.highPass));
    show(panel.querySelector('.crossover-lp'),describe(data?.lowPass));show(status,message);selectPass();
  };
  const read=async()=>{
    if(busy||!panel.open||panel.hidden)return;
    const token=++operation;
    busy=true;display(null,'Reading crossover…');
    try {
      const data=await session.readCrossover(id);
      if(!live(token))return;
      display(data);
      if(canEdit())await session.readChannelLinks();
    } catch(error) {if(live(token))show(status,diagnostic(error.message));}
    finally {if(token===operation){busy=false;controls();}}
  };
  panel.addEventListener('toggle',()=>{if(panel.open)void read();else {operation++;busy=false;display(null);}});
  refresh.addEventListener('click',read);pass.addEventListener('change',selectPass);bypass.addEventListener('change',controls);
  form.addEventListener('submit',async event=>{
    event.preventDefault();
    if(fields.disabled||!canEdit()||!form.reportValidity())return;
    const selected=pass.value,body={hz:hz.valueAsNumber,slope:bypass.checked?null:slope.value,bypass:bypass.checked};
    const token=++operation,device=session.deviceId,baseline=version(record);
    busy=true;controls();show(status,'Checking filters and link groups…');
    try {
      const before=await session.readCrossover(id,device);
      if(!live(token))return;
      await session.readChannelLinks(device);
      if(!live(token))return;
      if(!before?.lanWriteSupported||version(before)!==baseline) {
        display(before,'Crossover settings changed. Review both filters.');return;
      }
      if(!session.independent(id)||session.actionBusy||session.pending||session.uncertain){display(before);return;}
      await session.writeCrossover(id,selected,body,device);
      if(!live(token))return;
      const after=await session.readCrossover(id,device);
      if(!live(token))return;
      display(after,'Crossover read back from DSP');
      await session.readChannelLinks(device);
    } catch(error) {if(live(token))display(null,msg`Confirmation unavailable. ${diagnostic(error.message)}`);}
    finally {if(token===operation){busy=false;controls();}}
  });
  return ()=>{
    const next=session.canReadCrossover(id)?session.crossoverContext:null;
    panel.hidden=!next;
    if(context!==next){context=next;operation++;busy=false;panel.open=false;display(null);}
    controls();
  };
}

export function installOutputComparison(panel,session) {
  const picker=panel.querySelector('fieldset'),table=panel.querySelector('tbody'),button=panel.querySelector('button');
  const status=panel.querySelector('[role="status"]');
  let context=null,operation=0,outputs=[],selected=new Set(),waiting=new Set(),busy=false,lastRows='';
  const rows=()=>{
    const values=outputs.filter(c=>selected.has(c.id)).map(c=>{
      if(waiting.has(c.id))return [c.displayName,'Reading…','Reading…'];
      const record=session.crossoverRecords.get(c.id);
      return [c.displayName,record?describe(record.highPass):'Unavailable',record?describe(record.lowPass):'Unavailable'];
    });
    const key=JSON.stringify(values);
    if(key===lastRows)return;
    lastRows=key;
    table.replaceChildren(...values.map(values=>{
      const row=document.createElement('tr');
      row.insertCell().textContent=values[0];
      show(row.insertCell(),values[1]);
      show(row.insertCell(),values[2]);
      return row;
    }));
  };
  const read=async()=>{
    if(!panel.open||panel.hidden||busy)return;
    const token=++operation;busy=true;button.disabled=true;show(status,'Reading output crossovers…');
    waiting=new Set(outputs.map(channel=>channel.id));rows();
    let failed=0;
    for(const channel of outputs) {
      if(token!==operation||!panel.open||context!==session.crossoverContext)return;
      try {await session.readCrossover(channel.id);}catch {failed++;}
      if(token!==operation)return;
      waiting.delete(channel.id);rows();
    }
    if(token===operation){busy=false;button.disabled=false;rows();show(status,failed?msg`${failed} output readbacks unavailable`:'');}
  };
  panel.addEventListener('toggle',()=>{
    if(panel.open)void read();else{operation++;busy=false;button.disabled=false;}
  });
  button.addEventListener('click',read);
  return ()=>{
    const next=session.canReadCrossover('out1')?session.crossoverContext:null;
    panel.hidden=!next;
    if(context!==next){
      context=next;operation++;waiting.clear();busy=false;button.disabled=false;panel.open=false;
      outputs=next?session.channels.filter(c=>c.index>=4):[];
      selected=new Set(outputs.map(c=>c.id));
      const legend=document.createElement('legend');show(legend,'Visible outputs');picker.replaceChildren(legend);
      for(const c of outputs){
        const label=document.createElement('label'),box=document.createElement('input');
        box.type='checkbox';box.checked=true;label.append(box,' '+c.displayName);picker.append(label);
        box.addEventListener('change',()=>{if(box.checked)selected.add(c.id);else selected.delete(c.id);rows();});
      }
      show(status,'');
    }
    if(panel.open)rows();
  };
}

export function installPresets(panel,session) {
  const form=panel.querySelector('form'),{slot,presetName,load,store}=form.elements;
  const download=panel.querySelector('.preset-export'),status=panel.querySelector('[role="status"]');
  slot.replaceChildren(new Option('F00','F00'),...Array.from({length:19},(_,i)=>{
    const value='U'+String(i+1).padStart(2,'0');return new Option(value,value);
  }));
  let context=null,reviewed=null,busy=false;
  const render=()=>{
    const caps=session.capabilities,next=caps?.presetExportSupported||caps?.nativePresetWritable?session.settingsContext:null;
    panel.hidden=!next;
    if(context!==next){context=next;reviewed=null;panel.open=false;busy=false;form.reset();show(status,'');}
    form.hidden=caps?.nativePresetWritable!==true;
    form.querySelector('fieldset').disabled=busy||session.actionBusy||!!session.pending||session.uncertain||!session.instanceId;
    store.disabled=slot.value==='F00';download.hidden=caps?.presetExportSupported!==true;download.disabled=busy||session.actionBusy;
  };
  panel.addEventListener('toggle',()=>{if(panel.open)reviewed=session.revision;});
  slot.addEventListener('change',render);
  const write=async action=>{
    if(busy||panel.hidden||form.hidden||form.querySelector('fieldset').disabled)return;
    const storing=action==='store',target=slot.value,name=presetName.value.trim();
    if(storing&&(target==='F00'||!form.reportValidity()))return;
    if(storing&&!name)return validationHint(presetName,'Enter a name containing at least one non-space character.');
    const prompt=storing?msg`Overwrite ${target} on ${session.deviceId} with the current settings as “${name}”?`
      :msg`Load ${target} on ${session.deviceId} and replace the current settings?`;
    if(!window.confirm(translate(prompt)))return;
    const started=context;busy=true;render();show(status,storing?'Storing preset…':'Loading preset…');
    try {
      const result=await session.conditionalEdit('/preset/'+action,storing?{slot:target,name}:{slot:target},reviewed);
      if(started!==context)return;
      if(storing&&(result.confirmedFromDevice!==true||result.slot!==target||result.confirmedName!==name))
        throw new Error('Stored slot and name could not be confirmed');
      if(!storing&&!(result.payloadLength>0))throw new Error('Preset recall response incomplete');
      show(status,storing?msg`${target} · ${msg`${name} confirmed`}`:msg`${target} loaded · settings refreshed`);
    } catch(error){if(started===context)show(status,diagnostic(error.message));}
    finally {if(started===context){reviewed=session.revision;busy=false;render();}}
  };
  form.addEventListener('submit',event=>{event.preventDefault();void write('store');});
  load.addEventListener('click',()=>void write('load'));
  download.addEventListener('click',async()=>{
    if(download.disabled||download.hidden||!context)return;
    const started=context;busy=true;render();show(status,'Reading preset snapshot…');
    try {
      const data=await session.settingsRequest('/preset/export',{timeout:90000});
      if(started!==context)return;
      if(data.dspId!==session.deviceId||!Array.isArray(data.blocks)||!data.blocks.length)throw new Error('Snapshot is incomplete');
      const url=URL.createObjectURL(new Blob([JSON.stringify(data,null,2)],{type:'application/json'}));
      const a=document.createElement('a');a.href=url;a.download=`${session.deviceId}-preset.json`;a.click();
      setTimeout(()=>URL.revokeObjectURL(url),1000);show(status,'Snapshot exported');
    } catch(error){if(started===context)show(status,diagnostic(error.message));}
    finally {if(started===context){busy=false;reviewed=session.revision;render();}}
  });
  return render;
}

export function installChannelName(card,id,session) {
  const panel=card.querySelector('.channel-rename'),form=panel.querySelector('form'),input=form.elements.label;
  const button=form.querySelector('button'),status=panel.querySelector('[role="status"]');
  let context=null,previous=null,reviewed=null,busy=false,attempt=0;
  const path='/channels/'+encodeURIComponent(id)+'/name';
  const heading=card.querySelector('.channel-name');
  const title=name=>{
    const physical=session.channel(id)?.displayName??id;
    heading.textContent=name&&name!==physical?`${physical} · ${name}`:physical;
  };
  const render=()=>{
    const editable=session.capabilities?.channelNameWritable===true;
    const next=editable||session.readOnlySettings?session.settingsContext:null;
    panel.hidden=!next;
    form.hidden=!editable;
    if(context!==next){
      context=next;attempt++;previous=null;busy=false;panel.open=false;input.value='';show(status,'');title(null);
    }
    input.disabled=button.disabled=!editable||previous===null||busy||session.actionBusy||!!session.pending||session.uncertain||!session.instanceId;
  };
  const read=async()=>{
    const token=++attempt;
    previous=null;render();show(status,'Reading channel name…');
    try {
      const result=await session.settingsRequest(path);
      if(token!==attempt)return;
      if(typeof result.name!=='string')throw new Error('Stored channel name unavailable');
      input.value=previous=result.name;title(result.name);reviewed=session.revision;show(status,form.hidden?result.name:'');
    } catch(error){if(token===attempt)show(status,diagnostic(error.message));}
    finally {if(token===attempt)render();}
  };
  panel.addEventListener('toggle',()=>{if(panel.open)void read();else{attempt++;previous=null;render();}});
  form.addEventListener('submit',async event=>{
    event.preventDefault();if(button.disabled||!form.reportValidity())return;
    if(!input.value.trim())return validationHint(input,'Enter a name containing at least one non-space character.');
    const name=input.value;
    if(!window.confirm(translate(msg`Rename ${id} on ${session.deviceId} from “${previous}” to “${name}”?`)))return;
    const token=++attempt;busy=true;render();
    try {
      await session.conditionalEdit(path,{name,previousName:previous},reviewed);
      if(token!==attempt)return;
      const result=await session.settingsRequest(path);
      if(token!==attempt)return;
      if(result.name!==name)throw new Error('Channel name readback mismatch');
      input.value=previous=name;title(name);reviewed=session.revision;
      show(status,msg`${name} confirmed`);
    } catch(error){if(token===attempt){previous=null;show(status,msg`${diagnostic(error.message)}. Reopen to read the name.`);}}
    finally {busy=false;render();}
  });
  return render;
}

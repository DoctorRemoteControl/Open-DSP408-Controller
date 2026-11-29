import { diagnostic, msg, option, text, translate } from './i18n.mjs';

const channelId=id=>typeof id==='string'&&/^(in[a-d]|out[1-8])$/.test(id);
const storageUnavailable='Browser storage for the link plan is unavailable. Reload the page or allow site storage.';
const validPlan=(plan,firmware)=>plan?.firmware===firmware
  && Array.isArray(plan.channels)&&plan.channels.every(channelId)
  && Array.isArray(plan.memberIds)&&plan.memberIds.length>=2&&plan.memberIds.every(channelId)
  && (plan.operation==='create'?plan.channels.join()===plan.memberIds.join()
    :plan.operation==='dissolve'&&plan.channels.length===1&&plan.memberIds.includes(plan.channels[0]));

export function installLinkGroups(panel,session,offlineNotice) {
  const query=selector=>panel.querySelector(selector);
  const readButton=query('.link-read'),status=query('[role="status"]'),errorDetail=query('.link-error'),table=query('table');
  const readonly=query('.link-readonly'),editor=query('.link-editor'),choices=query('.link-choices');
  const fields=editor.querySelector('fieldset'),reviewButton=editor.querySelector('button');
  const {operation,bank,member}=editor.elements;
  const review=query('.link-review'),savedLabel=query('.link-saved'),pendingLabel=query('.link-pending'),summary=query('#link-review-summary'),impact=query('.link-impact');
  const applyButton=query('.link-apply'),cancelButton=query('.link-cancel'),resumeButton=query('.link-resume'),forgetButton=query('.link-forget');
  let context=null,attempt=0,busy=false,plan=null,saved=null,storageError=false;
  let shown=null,choicesKey=null,selected=new Set(),readWhenReady=false;
  const firmware=()=>session.capabilities?.deviceVersion;
  const name=id=>session.channel(id)?.displayName??id;
  const names=(ids,label=name)=>ids.map(label).join(', ');
  const physicalName=id=>{
    const label=name(id);
    return label.toLowerCase()===id?label:`${label} (${id})`;
  };
  const showStatus=(message,detail='')=>{text(status,message);text(errorDetail,detail);};
  const live=token=>token===attempt&&panel.open&&!panel.hidden;
  const canRequest=()=>panel.open&&!panel.hidden&&!busy&&!storageError&&session.canEditChannelLinks;

  function showOfflineNotice() {
    offlineNotice.hidden=session.connected||!Object.entries(session.linkPlanKeys).some(([version,key])=>{
      try {return validPlan(JSON.parse(localStorage.getItem(key)),version);}
      catch {return false;}
    });
  }

  function loadSaved() {
    const key=session.linkPlanStorageKey;
    saved=null;
    storageError=false;
    if(!key)return;
    try {
      const raw=localStorage.getItem(key);
      if(raw===null)return;
      const value=JSON.parse(raw);
      if(!validPlan(value,firmware()))throw new Error('Invalid saved link plan');
      saved={value,raw};
    } catch {
      storageError=true;
    }
  }

  function showRows(channels) {
    if(shown===channels&&table.hidden===!channels)return;
    shown=channels;
    table.hidden=!channels;
    const rows=(channels??[]).map(({channelId,ownerId,memberIds})=>{
      const row=document.createElement('tr');
      row.insertCell().textContent=name(channelId);
      row.insertCell().textContent=ownerId?name(ownerId):'—';
      const members=row.insertCell();
      if(!ownerId)text(members,'Unknown');
      else if(memberIds.length===1)text(members,'Independent');
      else members.textContent=names(memberIds);
      return row;
    });
    table.tBodies[0].replaceChildren(...rows);
  }

  function showChoices() {
    const channels=session.channels.filter(c=>channelId(c.id)).sort((a,b)=>a.index-b.index);
    const available=channels.filter(c=>c.id.startsWith(bank.value)&&session.independent(c.id));
    const linked=channels.filter(c=>session.linkFor(c.id)?.memberIds?.length>1);
    const key=JSON.stringify([available.map(c=>[c.id,c.displayName]),
      linked.map(c=>[c.id,c.displayName,names(session.linkFor(c.id).memberIds)])]);
    if(key===choicesKey)return;
    choicesKey=key;
    const previous=member.value;
    selected=new Set(available.filter(c=>selected.has(c.id)).map(c=>c.id));
    choices.querySelector('div').replaceChildren(...available.map(c=>{
      const label=document.createElement('label'),checkbox=document.createElement('input');
      checkbox.type='checkbox';
      checkbox.value=c.id;
      checkbox.checked=selected.has(c.id);
      label.append(checkbox,document.createTextNode(' '+physicalName(c.id)));
      return label;
    }));
    member.replaceChildren(option('Select a group member',''),...linked.map(c=>
      new Option(`${physicalName(c.id)} · ${names(session.linkFor(c.id).memberIds,physicalName)}`,c.id)));
    if(linked.some(c=>c.id===previous))member.value=previous;
  }

  function showReview(value) {
    if(!value)return;
    const owner=physicalName(value.memberIds[0]),members=names(value.memberIds,physicalName);
    if(value.operation==='dissolve') {
      text(summary,msg`Dissolve the group ${members}?`);
      text(impact,'Each channel keeps its current settings after the group is dissolved.');
    } else {
      text(summary,msg`${owner} will lead the group ${members}.`);
      text(impact,value.firmware==='FIR408 V0115P'
        ?'The leader’s processing settings and stored FIR coefficients will overwrite those of the other channels. This includes gain, delay, mute, polarity, EQ, dynamics and crossover.'
        : session.miniUsbProfile
          ?'The leader’s processing settings will overwrite those of the other channels. Each channel keeps its name. Outputs keep their routing.'
          :'The leader’s processing settings, including gain, delay, mute, polarity, EQ, dynamics and crossover, will overwrite those of the other channels.');
    }
  }

  function controls() {
    const editable=!!session.linkPlanStorageKey,canSend=canRequest();
    const value=saved?.value??plan,creating=operation.value==='create';
    readButton.disabled=busy||session.actionBusy;
    readonly.hidden=editable;
    editor.hidden=!editable||!session.linkGroups||!!value;
    fields.disabled=!canSend;
    bank.closest('label').hidden=!creating;
    choices.hidden=!creating;
    member.closest('label').hidden=creating;
    if(!editor.hidden)showChoices();
    reviewButton.disabled=creating?selected.size<2:!member.value;
    review.hidden=!editable||!value;
    savedLabel.hidden=pendingLabel.hidden=!saved;
    applyButton.hidden=cancelButton.hidden=!!saved;
    resumeButton.hidden=forgetButton.hidden=!saved;
    applyButton.disabled=resumeButton.disabled=forgetButton.disabled=!canSend;
    cancelButton.disabled=busy;
    if(!review.hidden)showReview(value);
  }

  function reset() {
    readWhenReady=false;
    attempt++;
    busy=false;
    plan=null;
    choicesKey=null;
    selected.clear();
    editor.reset();
    showStatus('');
    showRows(null);
  }

  async function read() {
    if(panel.hidden||!panel.open||readButton.disabled)return;
    const current=++attempt;
    plan=null;
    busy=true;
    loadSaved();
    controls();
    showStatus('Reading link groups…');
    try {
      await session.readChannelLinks();
      if(live(current))showStatus(storageError?storageUnavailable:'');
    } catch {
      if(live(current))showStatus('Link groups could not be read');
    } finally {
      if(current===attempt){busy=false;controls();}
    }
  }

  editor.addEventListener('change',event=>{
    if(event.target===bank)selected.clear();
    if(event.target.matches('input[type="checkbox"]')) {
      if(event.target.checked)selected.add(event.target.value);
      else selected.delete(event.target.value);
    }
    controls();
  });

  editor.addEventListener('submit',async event=>{
    event.preventDefault();
    loadSaved();
    if(!canRequest()||saved||editor.hidden||reviewButton.disabled){controls();return;}
    const channels=operation.value==='create'
      ?[...choices.querySelectorAll('input:checked')].map(input=>input.value)
      :[member.value];
    const body={operation:operation.value,channels};
    const current=++attempt;
    busy=true;
    controls();
    showStatus('Checking the link change…');
    try {
      const proposed=await session.settingsRequest('/links/plan',{method:'POST',body,timeout:45000});
      if(!live(current))return;
      if(!validPlan(proposed,firmware())||proposed.operation!==body.operation||proposed.channels.join()!==channels.join())
        throw new Error('The link plan did not match the requested change.');
      plan=proposed;
      showStatus('');
    } catch(error) {
      if(live(current))showStatus(msg`Link change could not be reviewed. ${diagnostic(error.message)}`);
    } finally {
      if(current===attempt){busy=false;controls();if(plan)applyButton.focus();}
    }
  });

  async function apply(resume) {
    loadSaved();
    const value=resume?saved?.value:!saved&&plan;
    if(!value||!canRequest()){controls();return;}
    const key=session.linkPlanStorageKey,raw=resume?saved.raw:JSON.stringify(value);
    const current=++attempt;
    busy=true;
    controls();
    try {
      if(resume) {
        showStatus('Reading link groups…');
        try {await session.readChannelLinks();}
        catch {
          if(live(current))showStatus('Link groups could not be read');
          return;
        }
      }
      if(!live(current)||!session.canEditChannelLinks||key!==session.linkPlanStorageKey)return;
      try {
        if(localStorage.getItem(key)!==(resume?raw:null))return;
        localStorage.setItem(key,raw);
      } catch {
        if(live(current))showStatus(storageUnavailable);
        return;
      }
      plan=null;
      loadSaved();
      showStatus('Applying and reading back link groups…');
      try {
        await session.applyChannelLinkPlan(value);
      } catch(error) {
        if(live(current))showStatus('Link change could not be verified. The plan is saved.',diagnostic(error.message));
        return;
      }
      try {
        if(localStorage.getItem(key)===raw)localStorage.removeItem(key);
        if(live(current))showStatus('Link groups verified on the DSP.');
      } catch {
        if(live(current))showStatus('Link groups verified on the DSP.',storageUnavailable);
      }
    } finally {
      if(current===attempt)busy=false;
      if(key===session.linkPlanStorageKey){loadSaved();controls();}
    }
  }

  readButton.addEventListener('click',read);
  panel.addEventListener('toggle',()=>{
    if(!panel.open){reset();return;}
    if(session.actionBusy)readWhenReady=true;
    else void read();
  });
  applyButton.addEventListener('click',()=>void apply(false));
  resumeButton.addEventListener('click',()=>void apply(true));
  cancelButton.addEventListener('click',()=>{plan=null;controls();reviewButton.focus();});
  forgetButton.addEventListener('click',()=>{
    loadSaved();
    if(!saved||!canRequest())return;
    const key=session.linkPlanStorageKey,raw=saved.raw;
    if(!window.confirm(translate('Forget the saved plan? Any settings already changed on the DSP will remain in effect.')))return;
    try {
      if(canRequest()&&key===session.linkPlanStorageKey&&localStorage.getItem(key)===raw)localStorage.removeItem(key);
    } catch {
      showStatus(storageUnavailable);
      return;
    }
    plan=null;
    loadSaved();
    void read();
  });
  window.addEventListener('storage',event=>{
    showOfflineNotice();
    if(event.key===session.linkPlanStorageKey||event.key===null){
      loadSaved();
      if(saved)plan=null;
      controls();
    }
  });

  return ()=>{
    showOfflineNotice();
    const available=!!session.settingsContext&&session.linkReadSupported;
    const current=available&&JSON.stringify([session.settingsContext,session.linkPlanStorageKey]);
    panel.hidden=!available;
    if(current!==context){
      context=current;
      panel.open=false;
      reset();
      loadSaved();
    }
    if(panel.open)showRows(session.linkGroups);
    controls();
    if(readWhenReady&&panel.open&&!readButton.disabled){
      readWhenReady=false;
      void read();
    }
  };
}

import {physical} from './processing.mjs';

export function createLinks(session,storage,current) {
  const endpoint=()=>{
    const d=session.selectedDevice;
    return d.id+' · '+(d.transport==='usb'?d.usbDevice||'USB':d.ip+':'+d.port);
  };
  function summary(raw) {
    if(!raw)return undefined;
    const plan=JSON.parse(raw);
    if(plan.firmware!==session.capabilities.deviceVersion||!['create','dissolve'].includes(plan.operation)
        ||!Array.isArray(plan.memberIds)||plan.memberIds.length<2
        ||!plan.memberIds.every(id=>session.channels.some(c=>c.id===id)))throw new Error('Invalid saved link plan.');
    return {plan:raw,firmware:plan.firmware,endpoint:endpoint(),members:plan.memberIds.map(physical),
      operation:plan.operation,active_slot:plan.activeSlot,copies_fir:plan.firmware==='FIR408 V0115P'};
  }
  async function read(){
    const {channels}=await session.readChannelLinks();current();
    const rows=channels.map(c=>{
      const grouped=c.memberIds?.length>1&&c.ownerId;
      const independent=c.ownerId===c.channelId&&c.memberIds?.length===1&&c.memberIds[0]===c.channelId;
      return {channel:physical(c.channelId),state:grouped?'linked':independent?'independent':'unknown',
        owner:grouped?physical(c.ownerId):null,members:grouped?c.memberIds.map(physical):[]};
    });
    return {firmware:session.capabilities.deviceVersion,endpoint:endpoint(),
      inputs:rows.filter(c=>c.channel.startsWith('In')),outputs:rows.filter(c=>c.channel.startsWith('Out')),
      saved_plan:session.linkPlanStorageKey?summary(storage.getItem(session.linkPlanStorageKey)):undefined};
  }
  async function write(operation,body){
    const key=session.linkPlanStorageKey;
    if(!key||!session.canEditChannelLinks)throw new Error('Link editing is unavailable.');
    const saved=storage.getItem(key);
    if(operation==='link-edit-preview'){
      if(saved!==null)throw new Error('Resume or discard the saved link plan first.');
      const channels=body.channel.split('+').map(id=>id.toLowerCase());
      if(!channels.every(id=>session.channel(id)))throw new Error('Invalid link channel.');
      const plan=await session.settingsRequest('/links/plan',{method:'POST',body:{operation:body.value,channels},timeout:45000});
      current();
      if(plan.operation!==body.value||plan.channels.join()!==channels.join())throw new Error('The reviewed plan differs from the requested edit.');
      const raw=JSON.stringify(plan),view=summary(raw);
      if(storage.getItem(key)!==null)throw new Error('Another link plan is pending.');
      storage.setItem(key,raw);
      return view;
    }
    if(saved===null||saved!==body.value)throw new Error('Link plan does not match this processor.');
    if(operation==='link-edit-discard'){storage.removeItem(key);return {ok:true};}
    await read();current();
    if(storage.getItem(key)!==saved)throw new Error('The saved plan changed.');
    await session.applyChannelLinkPlan(JSON.parse(saved));
    if(storage.getItem(key)===saved)storage.removeItem(key);
    return {ok:true,outcome:'verified'};
  }
  return {read,write};
}

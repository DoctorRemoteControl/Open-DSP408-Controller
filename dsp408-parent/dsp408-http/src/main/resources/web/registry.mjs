import {HttpApi} from './model.mjs';
import {locale} from './console/i18n.js';
const de=locale.startsWith('de');
if(de){
  document.documentElement.lang='de';
  document.title='DSP408 · Geräteverwaltung';
  for(const el of document.querySelectorAll('[data-de]'))el.textContent=el.dataset.de;
}
const api=new HttpApi(),status=document.querySelector('[role=status]'),verify=document.querySelector('#verify');
verify.checked=sessionStorage.getItem('dsp408.verify')==='on';
verify.addEventListener('change',()=>sessionStorage.setItem('dsp408.verify',verify.checked?'on':'off'));
const form=document.querySelector('form'),fields=form.elements;
fields.transport.addEventListener('change',()=>{
  const usb=fields.transport.value==='usb';
  for(const field of [fields.host,fields.port])field.disabled=field.closest('label').hidden=usb;
  fields.usbDevice.disabled=fields.usbDevice.closest('label').hidden=!usb;
});
form.addEventListener('submit',async e=>{
  e.preventDefault();
  const value=Object.fromEntries(new FormData(form));
  if(value.port)value.port=Number(value.port);
  if(!value.usbDevice)delete value.usbDevice;
  form.querySelector('fieldset').disabled=true;
  try{
    const result=await api.request('/api/v1/devices',{method:'POST',body:{...value,autoConnect:false}});
    sessionStorage.setItem('dsp408.selected-device',result.device.id);
    location.assign('./');
  }catch(error){status.textContent=error.message;}
  finally{form.querySelector('fieldset').disabled=false;}
});
try {
  const {mode}=await api.request('/api/v1/devices');
  document.querySelector('#registry').hidden=mode!=='managed';
}catch(error){status.textContent=error.message;}

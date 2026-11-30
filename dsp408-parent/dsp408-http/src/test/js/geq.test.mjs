import assert from 'node:assert/strict';
import {test} from 'node:test';
import {createProcessing} from '../../main/resources/web/processing.mjs';

test('only standard DSP408 inputs expose cached GEQ readback, without GEQ writes', async () => {
  const paths=[];
  const session={channels:[{id:'ina'},{id:'inb'},{id:'out1'}],
    capabilities:{deviceVersion:'DSP408 V0104',firmwareRecognized:true},
    canReadCrossover:()=>false,
    settingsRequest:async path=>{
      paths.push(path);
      return {id:'inb',bands:[{bandIndex:3,frequencyHz:31.5,gainDb:-2.3}]};
    }};
  const processing=createProcessing(session,()=>{});
  assert.deepEqual(processing.readChannels()['geq-json'],['InA','InB']);
  assert.deepEqual(await processing.read('geq-json',{channel:'InB'}),{
    firmware:'DSP408 V0104',channel:'InB',bands:[{band:3,frequency_hz:31.5,gain_db:-2.3}]});
  await assert.rejects(processing.read('geq-json',{channel:'Out1'}));
  assert.ok(!processing.writeChannels().geq);
  for(const version of ['DSP408 V0104P','FIR408 V0113P','DSP204 V0104','4x4MINI V010']) {
    session.capabilities.deviceVersion=version;
    assert.deepEqual(processing.readChannels()['geq-json'],[]);
    await assert.rejects(processing.read('geq-json',{channel:'InA'}));
  }
  assert.deepEqual(paths,['/channels/inb/geq']);
});

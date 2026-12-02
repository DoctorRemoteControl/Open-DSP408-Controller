import assert from 'node:assert/strict';
import {writeFile} from 'node:fs/promises';
import {chromium} from 'playwright-core';
const [origin,output]=process.argv.slice(2);
if(!/^http:\/\/127\.0\.0\.1:\d+$/.test(origin)||!output)throw new Error('An explicit owned loopback runtime and result path are required.');
const result={ok:false,origin,simulatedOnly:true};let browser;
try {
 browser=await chromium.launch({headless:true,...(process.env.DSP408_BROWSER_BIN?{executablePath:process.env.DSP408_BROWSER_BIN}:{}),args:['--no-sandbox']});
 const page=await browser.newPage({viewport:{width:390,height:844},hasTouch:true,reducedMotion:'reduce'});
 const errors=[];page.on('pageerror',e=>errors.push(e.message));
 await page.goto(origin+'/app/',{timeout:15000});
 await page.locator('#active-device-trigger:visible, #host-connect:visible').first().waitFor();
 if(await page.locator('#active-device-trigger').isVisible())await page.locator('#active-device-trigger').click();
 const selector=page.locator('#host-connection form select').last();
 await selector.selectOption('writable');
 await page.locator('#host-connect').click();
 const channel=page.locator('.channel[data-channel="Out8"]');
 await page.waitForFunction(()=>document.querySelector('#connection')?.dataset.state==='online',null,{timeout:15000});
 await channel.locator('.strip-disclosure').click();
 const gain=channel.locator('input[type=range]');
 const currentPosition=Number(await gain.inputValue());
 const [position,target]=currentPosition===157?[156,-12.4]:[157,-12.3];
 const started=performance.now();
 const [raw]=await Promise.all([
  page.waitForResponse(r=>r.url().endsWith('/writable/parameters/write')&&r.request().method()==='POST'),
  gain.fill(String(position))
 ]);
 const write=await raw.json();
 assert.equal(write.status,'ACKNOWLEDGED');
 assert.equal(write.channelId,'out8');
 assert.equal(write.normalizedValue,target);
 result.timing=await raw.headerValue('Server-Timing');
 assert.match(result.timing,/backend;dur=/);
 await channel.getByText('Command accepted · Readback pending').waitFor();
 result.feedbackMs=performance.now()-started;
 result.channels=await page.locator('#view-overview .channel').count();assert.equal(result.channels,12);
 assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
 await page.screenshot({path:output+'.png',fullPage:false});
 await page.locator('#active-device-trigger').click();
 await page.locator('#host-disconnect').click();
 await page.locator('#host-connect').waitFor();
 assert.deepEqual(errors,[]);result.ok=true;
} catch(error){result.error=error.stack;process.exitCode=1;}
finally{await browser?.close();await writeFile(output,JSON.stringify(result,null,2));}

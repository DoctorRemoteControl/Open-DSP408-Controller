import { msg, word, text, option, diagnostic } from './i18n.mjs';

const sourceLabels = ['Analog input', 'Pink noise', 'White noise', 'Sine'];
const sourceValues = ['analoginput', 'pinknoise', 'whitenoise', 'sine'];

export function installTestTonePanel(panel, session) {
  const form = panel.querySelector('form');
  const {source, frequency} = form.elements;
  const current = panel.querySelector('#test-tone-current');
  const status = panel.querySelector('#test-tone-status');
  const readButton = panel.querySelector('#test-tone-read');
  const applyButton = panel.querySelector('#test-tone-apply');
  let settings = null, busy = false, generation = null, sequence = 0;

  const firmware = () => session.capabilities?.deviceVersion;
  const available = () => (session.compactLanProfile || ['DSP408 V0104', 'DSP408 V0104P'].includes(firmware()))
    && session.connected && session.serverReachable && session.snapshotHealthy;
  const canWrite = () => (session.compactLanProfile || (firmware() === 'DSP408 V0104' && session.selectedDevice?.transport !== 'usb'))
    && settings && settings.writable !== false;

  function renderControls() {
    const ready = available() && canWrite() && !busy;
    form.hidden = !canWrite();
    readButton.disabled = busy || !available();
    source.disabled = !ready;
    frequency.disabled = !ready || source.value !== 'sine';
    applyButton.disabled = !ready || !source.value
      || (source.value === 'sine' && !frequency.value)
      || (source.value !== 'analoginput' && source.value !== 'sine'
        && settings.sineFrequenciesHz[settings.sineSelectorRaw] === undefined);
  }

  function show(reply) {
    if (!Number.isInteger(reply?.sourceRaw) || !Number.isInteger(reply?.sineSelectorRaw)
        || !Array.isArray(reply.sineFrequenciesHz) || reply.sineFrequenciesHz.length === 0
        || !reply.sineFrequenciesHz.every(hz => Number.isFinite(hz) && hz > 0)) {
      throw new Error('Test tone settings are unavailable.');
    }
    settings = reply;
    const hz = settings.sineFrequenciesHz[settings.sineSelectorRaw];
    source.value = sourceValues[settings.sourceRaw] ?? '';
    frequency.replaceChildren(option('Choose frequency', ''),
      ...settings.sineFrequenciesHz.map((value, index) => new Option(`${value} Hz`, index)));
    frequency.value = hz === undefined ? '' : String(settings.sineSelectorRaw);
    const stored = source.value ? word(sourceLabels[settings.sourceRaw]) : msg`Unknown source (raw ${settings.sourceRaw})`;
    text(current,msg`${stored} · ${hz === undefined ? msg`Unknown sine selector (raw ${settings.sineSelectorRaw})` : msg`${hz} Hz stored`}`);
  }

  async function request(edit = null) {
    if (!panel.open || busy || !available()) return;
    const token = ++sequence;
    const target = session.deviceId;
    busy = true;
    text(status,edit ? 'Applying and checking test tone…' : 'Reading test tone…');
    renderControls();
    try {
      if (edit) await session.writeTestTone(edit.source, edit.raw, target);
      if (token !== sequence) return;
      const reply = await session.readTestTone(target);
      if (token !== sequence) return;
      show(reply);
      text(status,edit ? 'Test tone read back from DSP.' : canWrite() ? '' : 'Stored test tone settings are read-only.');
    } catch (error) {
      if (token !== sequence) return;
      settings = null;
      text(current,'');
      text(status,diagnostic(error.message));
    } finally {
      if (token === sequence) {
        busy = false;
        renderControls();
      }
    }
  }

  panel.addEventListener('toggle', () => { if (panel.open) void request(); });
  readButton.addEventListener('click', () => { void request(); });
  source.addEventListener('change', renderControls);
  frequency.addEventListener('change', renderControls);
  form.addEventListener('submit', event => {
    event.preventDefault();
    if (!applyButton.disabled) void request({source: source.value, raw: Number(frequency.value)});
  });

  return () => {
    panel.hidden = !available();
    if (panel.hidden || generation !== session.generation) {
      generation = session.generation;
      sequence++;
      panel.open = false;
      settings = null;
      busy = false;
      text(current,'');
      text(status,'');
    }
    renderControls();
  };
}

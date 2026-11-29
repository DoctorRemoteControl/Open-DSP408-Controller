// Device values are plain template arguments. Wrap other UI phrases in word() or msg().
export const word=key=>({key,values:[]});
export function msg(parts,...values) {
  return {key:parts.reduce((key,part,i)=>key+(i?'{'+(i-1)+'}':'')+part,''),values};
}

const bindings=new WeakMap();
const key='dsp408.language';
let language='en';

export function diagnostic(detail) {
  if(german.has(detail))return word(detail);
  const http=/^Server returned HTTP (\d+)\.$/.exec(detail);
  if(http)return msg`Server returned HTTP ${http[1]}.`;
  for(const prefix of ['The interactive write was rejected before transmission: ',
    'The DSP acknowledged the write, but fresh readback failed: ',
    'The write may have reached the DSP; no acknowledgement was established: ']){
    if(detail.startsWith(prefix))return {key:prefix+'{0}',values:[detail.slice(prefix.length)]};
  }
  // Preserve third-party diagnostics verbatim, including firmware identifiers.
  return {key:'{0}',de:'Meldung: {0}',values:[detail]};
}

export function translate(message) {
  const structured=message!=null&&typeof message==='object';
  const source=structured?message.key:String(message);
  const translated=language==='de'?(message?.de??german.get(source)??source):source;
  if(!structured)return translated;
  return translated.replace(/\{(\d+)\}/g,(_,i)=>{
    const value=message.values[i];
    return value!=null&&typeof value==='object'?translate(value):String(value);
  });
}

function bind(node,property,source) {
  let entry=bindings.get(node);
  if(!entry){entry=new Map();bindings.set(node,entry);}
  entry.set(property,source);
  apply(node,property,source);
}

function apply(node,property,source) {
  const value=translate(source);
  if(property==='text'){
    if(node.textContent!==value)node.textContent=value;
  }else if(node.getAttribute(property)!==value)node.setAttribute(property,value);
}

export const text=(node,source)=>bind(node,'text',source);
export const attr=(node,name,source)=>bind(node,name,source);
export function option(label,value) {
  const node=new Option('',value);
  text(node,label);
  return node;
}

// Register markup before inserting device values. Each text node keeps its surrounding
// whitespace and siblings (for example a checkbox, icon or the unit beside a label).
export function registerMarkup(root) {
  const walker=document.createTreeWalker(root,NodeFilter.SHOW_ELEMENT|NodeFilter.SHOW_TEXT);
  for(let node=root;node;node=walker.nextNode()) {
    if(node.nodeType===Node.TEXT_NODE){
      const label=node.data.trim();
      if(german.has(label)){
        const padding=node.data.match(/^(\s*)[\s\S]*?(\s*)$/);
        text(node,msg`${padding[1]}${word(label)}${padding[2]}`);
      }
    }else if(node.nodeType===Node.ELEMENT_NODE){
      for(const name of ['aria-label','title','placeholder']){
        const label=node.getAttribute(name);
        if(german.has(label))attr(node,name,label);
      }
    }
  }
}

function validationMessage(field) {
  const validity=field.validity;
  if(validity.badInput)return 'Enter a number.';
  if(validity.valueMissing)return 'Enter a value.';
  if(validity.patternMismatch&&field.name==='label')return 'Use 1–8 printable ASCII characters.';
  if(validity.patternMismatch&&field.name==='presetName')return 'Use 1–14 printable ASCII characters.';
  if(validity.rangeUnderflow)return msg`Minimum: ${field.min}.`;
  if(validity.rangeOverflow)return msg`Maximum: ${field.max}.`;
  if(validity.stepMismatch)return msg`Choose a value in steps of ${field.step}.`;
  return null;
}

export function validationHint(field,message) {
  const form=field.form;
  let hint=form.querySelector('.validation-hint');
  if(!hint){
    hint=document.createElement('p');
    hint.className='validation-hint';
    hint.setAttribute('role','alert');
    form.append(hint);
  }
  text(hint,message);
  field.focus();
}

export function installLanguage(select) {
  try {language=localStorage.getItem(key)==='de'?'de':'en';}catch {language='en';}
  select.value=language;
  document.documentElement.lang=language;
  registerMarkup(document);
  document.addEventListener('invalid',event=>{
    const field=event.target,message=field.form&&validationMessage(field);
    if(!message)return;
    event.preventDefault();
    if(field===field.form.querySelector(':is(input,select,textarea):invalid'))validationHint(field,message);
  },true);
  for(const type of ['input','reset','submit'])document.addEventListener(type,event=>{
    const form=event.target.closest('form');
    form?.querySelector('.validation-hint')?.remove();
  },true);
  select.addEventListener('change',()=>{
    language=select.value==='de'?'de':'en';
    try {localStorage.setItem(key,language);}catch { /* Private storage can be unavailable. */ }
    document.documentElement.lang=language;
    const walker=document.createTreeWalker(document,NodeFilter.SHOW_ELEMENT|NodeFilter.SHOW_TEXT);
    for(let node=walker.nextNode();node;node=walker.nextNode()){
      for(const [property,source] of bindings.get(node)??[])apply(node,property,source);
    }
  });
}

const german=new Map([
  // Static controls and accessibility labels
  ['Language','Sprache'],
  ['DSP Raider — Signal control','DSP Raider — Signalsteuerung'],
  ['Skip to channels','Zu den Kanälen springen'],
  ['DSP Raider home','DSP Raider Startseite'],
  ['NETWORK AUDIO CONTROL','NETZWERK-AUDIOSTEUERUNG'],
  ['Connecting to server','Verbindung zum Server wird hergestellt'],
  ['YOUR NETWORK. YOUR SOUND.','DEIN NETZWERK. DEIN SOUND.'],
  ['Signal control','Signalsteuerung'],
  ['Every channel, right where you need it.','Alle Kanäle im Überblick.'],
  ['CHANNELS','KANÄLE'],
  ['Processor connection','Prozessorverbindung'],
  ['PROCESSOR','PROZESSOR'],
  ['Loading devices…','Geräte werden geladen…'],
  ['Waiting for server','Warten auf den Server'],
  ['DEVICE','GERÄT'],
  ['Unknown','Unbekannt'],
  ['SNAPSHOT','GERÄTESTAND'],
  ['Connect','Verbinden'],
  ['Refresh','Aktualisieren'],
  ['Refresh all processor settings','Alle Prozessoreinstellungen neu lesen'],
  ['Add USB device','USB-Gerät hinzufügen'],
  ['Device ID','Geräte-ID'],
  ['USB selector','USB-Geräteauswahl'],
  ['Automatic','Automatisch'],
  ['Register USB device','USB-Gerät registrieren'],
  ['Leave the selector blank when only one DSP is attached. Otherwise enter its Linux device path or Windows HID selector.','Bei nur einem angeschlossenen DSP kann die Geräteauswahl leer bleiben. Bei mehreren Geräten den Linux-Gerätepfad oder die Windows-HID-Kennung eingeben.'],
  ['Waiting for updates','Warten auf Aktualisierungen'],
  ['Channel view and verification','Kanalansicht und Prüfung'],
  ['Channel group','Kanalgruppe'],
  ['All channels','Alle Kanäle'],
  ['Inputs','Eingänge'],
  ['Outputs','Ausgänge'],
  ['Verification settings','Einstellungen zur Prüfung'],
  ['Read back after every change','Nach jeder Änderung zurücklesen'],
  ['Test tone','Testton'],
  ['Read test tone','Testton lesen'],
  ['Test tone source','Testtonquelle'],
  ['Choose source','Quelle wählen'],
  ['Analog input','Analogeingang'],
  ['Pink noise','Rosa Rauschen'],
  ['White noise','Weißes Rauschen'],
  ['Sine','Sinus'],
  ['Sine frequency','Sinusfrequenz'],
  ['Apply test tone','Testton übernehmen'],
  ['Preset slot','Preset-Speicherplatz'],
  ['Load preset','Preset laden'],
  ['Preset name','Preset-Name'],
  ['Store preset','Preset speichern'],
  ['Export snapshot','Gerätestand exportieren'],
  ['Compare output crossovers','Ausgangsweichen vergleichen'],
  ['Visible outputs','Sichtbare Ausgänge'],
  ['Read outputs','Ausgänge lesen'],
  ['Output crossovers','Ausgangsweichen'],
  ['Output','Ausgang'],
  ['High-pass','Hochpass'],
  ['Low-pass','Tiefpass'],
  ['Channel links','Kanalverknüpfungen'],
  ['Read link groups','Kanalgruppen lesen'],
  ['Edit link groups','Kanalgruppen bearbeiten'],
  ['Link operation','Aktion für die Kanalgruppe'],
  ['Create group','Gruppe erstellen'],
  ['Dissolve group','Gruppe auflösen'],
  ['Channel bank','Kanaltyp'],
  ['Independent channels','Unabhängige Kanäle'],
  ['Group member','Gruppenmitglied'],
  ['Select a group member','Gruppenmitglied auswählen'],
  ['Review link change','Änderung prüfen'],
  ['Apply link change','Änderung anwenden'],
  ['Cancel','Abbrechen'],
  ['Saved change','Gespeicherte Änderung'],
  ['A link change is saved for this address. Reconnect the processor to check its progress.','Für diese Geräteadresse ist eine Änderung der Kanalgruppe gespeichert. Den Prozessor erneut verbinden, um den Fortschritt zu prüfen.'],
  ['Channel link editing is available for this firmware over LAN.','Bei dieser Firmware lassen sich Kanalgruppen über LAN bearbeiten.'],
  ['Resume saved link change','Gespeicherte Änderung fortsetzen'],
  ['Forget saved plan','Gespeicherten Plan verwerfen'],
  ['A link change is saved in this browser. Read the group membership and review the change before resuming.','Eine Änderung der Kanalgruppe ist in diesem Browser gespeichert. Vor dem Fortsetzen die Gruppenzugehörigkeit und die Änderung prüfen.'],
  ['Forget the saved plan? Any settings already changed on the DSP will remain in effect.','Gespeicherten Plan verwerfen? Bereits auf dem DSP geänderte Einstellungen bleiben wirksam.'],
  ['Link groups are read-only for this processor.','Kanalgruppen sind bei diesem Prozessor schreibgeschützt.'],
  ['{0} will lead the group {1}.','{0} wird Führungskanal der Gruppe {1}.'],
  ['Dissolve the group {0}?','Gruppe {0} auflösen?'],
  ['Each channel keeps its current settings after the group is dissolved.','Nach dem Auflösen behält jeder Kanal seine aktuellen Einstellungen.'],
  ['The leader’s processing settings, including gain, delay, mute, polarity, EQ, dynamics and crossover, will overwrite those of the other channels.','Die Verarbeitungseinstellungen des Führungskanals für Verstärkung, Verzögerung, Stummschaltung, Polarität, EQ, Dynamik und Frequenzweiche überschreiben die Werte der übrigen Kanäle.'],
  ['The leader’s processing settings will overwrite those of the other channels. Each channel keeps its name. Outputs keep their routing.','Die Verarbeitungseinstellungen des Führungskanals überschreiben die Werte der übrigen Kanäle. Jeder Kanal behält seinen Namen. Ausgänge behalten ihr Routing.'],
  ['The leader’s processing settings and stored FIR coefficients will overwrite those of the other channels. This includes gain, delay, mute, polarity, EQ, dynamics and crossover.','Die Verarbeitungseinstellungen und gespeicherten FIR-Koeffizienten des Führungskanals überschreiben die Werte der übrigen Kanäle. Dazu gehören Verstärkung, Verzögerung, Stummschaltung, Polarität, EQ, Dynamik und Frequenzweiche.'],
  ['Checking the link change…','Änderung der Kanalgruppe wird geprüft…'],
  ['The link plan did not match the requested change.','Der Plan der Kanalgruppe entspricht nicht der angeforderten Änderung.'],
  ['Link change could not be reviewed. {0}','Änderung der Kanalgruppe konnte nicht geprüft werden. {0}'],
  ['Applying and reading back link groups…','Kanalgruppen werden geändert und vom DSP zurückgelesen…'],
  ['Link groups verified on the DSP.','Kanalgruppen am DSP überprüft.'],
  ['Link change could not be verified. The plan is saved.','Die Änderung der Kanalgruppe konnte nicht überprüft werden. Der Plan ist gespeichert.'],
  ['Browser storage for the link plan is unavailable. Reload the page or allow site storage.','Der Browserspeicher für den Plan ist nicht verfügbar. Die Seite neu laden oder den Webseitenspeicher erlauben.'],
  ['Channel link groups','Verknüpfte Kanalgruppen'],
  ['Channel','Kanal'],
  ['Group owner','Führungskanal'],
  ['Members','Mitglieder'],
  ['Finding your processors','Prozessoren werden gesucht'],
  ['Connecting to the DSP server. No device settings are changed.','Die Verbindung zum DSP-Server wird hergestellt. Alle Geräteeinstellungen bleiben erhalten.'],
  ['Retry server','Verbindung erneut versuchen'],
  ['DSP channels','DSP-Kanäle'],
  ['Local network control','Steuerung im lokalen Netzwerk'],
  ['Changes are sent only when you use a control.','Änderungen werden beim Betätigen eines Bedienelements gesendet.'],
  ['Channel name','Kanalname'],
  ['Save name','Namen speichern'],
  ['LEVEL','PEGEL'],
  ['Awaiting confirmed level','Warten auf bestätigten Pegel'],
  ['Gain','Verstärkung'],
  ['Mute','Stummschalten'],
  ['Delay','Verzögerung'],
  ['Apply','Übernehmen'],
  ['Crossover (read-only)','Frequenzweiche (nur lesen)'],
  ['Crossover','Frequenzweiche'],
  ['Read crossover','Weiche lesen'],
  ['Cutoff (Hz)','Grenzfrequenz (Hz)'],
  ['Slope (dB/octave)','Flankensteilheit (dB/Oktave)'],
  ['Apply crossover','Weiche übernehmen'],
  ['Dynamics','Dynamik'],
  ['Processor','Prozessor'],
  ['Read dynamics','Dynamik lesen'],
  ['Dynamics threshold (dB)','Schwellenwert (dB)'],
  ['Attack (ms)','Ansprechzeit (ms)'],
  ['Release (ms)','Rücklaufzeit (ms)'],
  ['Hold (ms)','Haltezeit (ms)'],
  ['Knee (dB)','Kniebreite (dB)'],
  ['Compressor ratio','Kompressionsverhältnis'],
  ['Apply dynamics','Dynamik übernehmen'],
  ['Routing matrix','Routing-Matrix'],
  ['Read routing','Routing lesen'],
  ['Sources','Quellen'],
  ['Apply routes','Signalwege übernehmen'],
  ['Mix gain','Mischpegel'],
  ['Mix input','Mischeingang'],
  ['Mix gain (dB)','Mischpegel (dB)'],
  ['Apply mix gain','Mischpegel übernehmen'],
  ['Parametric EQ','Parametrischer EQ'],
  ['Read bands','Bänder lesen'],
  ['Selected PEQ band','Gewähltes PEQ-Band'],
  ['Filter type','Filtertyp'],
  ['Frequency (Hz)','Frequenz (Hz)'],
  ['PEQ gain (dB)','PEQ-Verstärkung (dB)'],
  ['Band bypass','Band-Bypass'],
  ['Apply PEQ band','PEQ-Band übernehmen'],
  ['Waiting for device state','Warten auf den Gerätestatus'],
  // Editor feedback, status and confirmations
  ["INPUTS","EINGÄNGE"],
  ["OUTPUTS","AUSGÄNGE"],
  ["IN","EIN"],
  ["OUT","AUS"],
  ["{0} gain","{0} Verstärkung"],
  ["{0} delay in milliseconds","{0} Verzögerung in Millisekunden"],
  ["{0} level","{0} Pegel"],
  ["{0} mute","{0} stummschalten"],
  ["{0} phase inversion","{0} Phasenumkehr"],
  ["Apply {0} delay","Verzögerung für {0} übernehmen"],
  ["{0} decibels","{0} Dezibel"],
  ["dB (editor)","dB (Editor)"],
  ["Reading link groups…","Kanalgruppen werden gelesen…"],
  ["Link groups could not be read","Kanalgruppen konnten nicht gelesen werden"],
  ["Independent","Unabhängig"],
  ["Link membership unknown","Gruppenzugehörigkeit unbekannt"],
  ["Linked · owner {0} · {1}","Verknüpft · Führungskanal {0} · {1}"],
  ["{0} · edits locked","{0} · Bearbeitung gesperrt"],
  ["Choose ratio","Verhältnis wählen"],
  ["Compressor","Kompressor"],
  ["Stored bypass {0}","Gespeicherter Bypass {0}"],
  ["on","ein"],
  ["off","aus"],
  ["Stored dynamics settings cannot be edited.","Die gespeicherten Dynamikeinstellungen lassen sich nur lesen."],
  ["Reading dynamics…","Dynamik wird gelesen…"],
  ["Writing and checking dynamics…","Dynamik wird geschrieben und geprüft…"],
  ["Dynamics settings changed. Review the current values.","Die Dynamikeinstellungen haben sich geändert. Bitte die aktuellen Werte prüfen."],
  ["{0} read back from DSP","{0} vom DSP zurückgelesen"],
  ["Confirmation unavailable. {0}","Bestätigung fehlt. {0}"],
  ["Stored routing settings cannot be edited.","Die gespeicherten Routing-Einstellungen lassen sich nur lesen."],
  ["Reading routing…","Routing wird gelesen…"],
  ["Writing and checking routing…","Routing wird geschrieben und geprüft…"],
  ["Routing settings changed. Review the current values.","Das Routing hat sich geändert. Bitte die aktuellen Werte prüfen."],
  ["Routes read back from DSP","Signalwege vom DSP zurückgelesen"],
  ["Mix gain read back from DSP","Mischpegel vom DSP zurückgelesen"],
  ["Choose type","Filtertyp wählen"],
  ["Channel-wide bypass on","Bypass für den gesamten Kanal ein"],
  ["Channel-wide bypass off","Bypass für den gesamten Kanal aus"],
  ["Channel-wide bypass unknown","Bypass für den gesamten Kanal unbekannt"],
  ["Linked channel · band edits unavailable","Kanal verknüpft · Bandbearbeitung gesperrt"],
  ["Reading PEQ bands…","PEQ-Bänder werden gelesen…"],
  ["Writing and checking PEQ band…","PEQ-Band wird geschrieben und geprüft…"],
  ["Band read back from DSP","Band vom DSP zurückgelesen"],
  ["Band confirmation unavailable. {0}","Bandbestätigung fehlt. {0}"],
  ["Clipping","Übersteuerung"],
  ["Compressor active","Kompressor aktiv"],
  ["Limiter active","Limiter aktiv"],
  ["CLIP unknown","CLIP unbekannt"],
  ["LIMIT unknown","LIMIT unbekannt"],
  ["Live level","Live-Pegel"],
  ["Last reading · stale","Letzter Messwert · veraltet"],
  ["Sending…","Wird gesendet…"],
  ["Preview","Vorschau"],
  ["Read back","Zurückgelesen"],
  ["Unconfirmed","Unbestätigt"],
  ["Muted","Stumm"],
  ["Set mute","Stummschalten"],
  ["Write and verify from the device.","Schreiben und vom Gerät zurücklesen."],
  ["No confirmed readback mapping is available.","Für diesen Parameter ist keine bestätigte Rücklesung verfügbar."],
  ["Wait for the device ACK without an extra readback.","Gerätebestätigung (ACK) abwarten."],
  ["{0} · waiting for device response…","{0} · Warten auf Geräteantwort…"],
  ["{0} conflict · draft {1} · current {2} · review before sending","Konflikt bei {0} · Entwurf {1} · aktuell {2} · vor dem Senden prüfen"],
  ["read back","zurückgelesen"],
  ["ACK received","ACK erhalten"],
  ["not sent","nicht gesendet"],
  ["outcome unknown","Ergebnis unbekannt"],
  ["Gain preview · release to send","Verstärkungsvorschau · zum Senden loslassen"],
  ["Connect the device to enable controls","Zum Bedienen das Gerät verbinden"],
  ["Firmware profile is not recognized","Das Firmwareprofil ist unbekannt"],
  ["Refresh required before another write","Vor erneutem Schreiben aktualisieren"],
  ["USB monitoring only","Nur Überwachung über USB"],
  ["Readback verification enabled","Prüfung durch Rücklesen aktiv"],
  ["Fast control · ACK response","Schnellsteuerung · ACK-Antwort"],
  ["Default","Standard"],
  ["Automatic selection","Automatische Auswahl"],
  ["No device selected","Kein Gerät ausgewählt"],
  ["Server online","Server erreichbar"],
  ["Server unreachable","Server nicht erreichbar"],
  ["Finding server","Server wird gesucht"],
  ["Live updates","Live-Aktualisierung"],
  ["Connecting live updates…","Live-Verbindung wird hergestellt…"],
  ["Reconnecting · controls paused","Verbindung wird wiederhergestellt · Bedienung pausiert"],
  ["Updates paused","Aktualisierung pausiert"],
  ["Polling compatibility","Aktualisierung durch Abfragen"],
  ["Working…","In Arbeit…"],
  ["Connected","Verbunden"],
  ["Disconnected","Getrennt"],
  ["Not identified","Nicht identifiziert"],
  ["Live controls","Live-Steuerung"],
  ["Read-only settings","Einstellungen nur lesbar"],
  ["Input signal","Eingangssignal"],
  ["No input signal","Kein Eingangssignal"],
  ["Input clipping","Eingänge übersteuert"],
  ["Read-only meters","Nur Pegelanzeige"],
  ["Ready","Bereit"],
  ["Changed","Geändert"],
  ["empty","leer"],
  ["unknown","unbekannt"],
  ["loading","wird geladen"],
  ["syncing","wird synchronisiert"],
  ["failed","fehlgeschlagen"],
  ["Please wait…","Bitte warten…"],
  ["Reconnect","Erneut verbinden"],
  ["Disconnect","Trennen"],
  ["USB changes require a fresh readback. Available controls depend on the firmware and Controller host.","USB-Änderungen werden frisch zurückgelesen. Welche Bedienelemente verfügbar sind, hängt von Firmware und Controller-Host ab."],
  ["TCP changes can use the device ACK. Enable readback to verify each change. Controls without a confirmed mapping will be disabled.","Bei TCP kann das Gerät Änderungen mit ACK quittieren. Zum Prüfen jeder Änderung das Rücklesen aktivieren. Bedienelemente ohne bestätigte Rücklesung werden dann gesperrt."],
  ["Write outcome uncertain. Reconnect before another edit.","Das Schreibergebnis ist ungewiss. Vor der nächsten Änderung erneut verbinden."],
  ["Write outcome uncertain. Reconnect if disconnected, then Refresh before changing another value.","Das Schreibergebnis ist ungewiss. Bei getrennter Verbindung erneut verbinden und vor weiteren Änderungen aktualisieren."],
  ["Gain, mute and delay changes are verified by the DSP.","Verstärkung, Stummschaltung und Verzögerung werden vom DSP bestätigt."],
  ["Live meters, stored settings and checked USB link edits are available.","Live-Pegel, gespeicherte Einstellungen und geprüfte USB-Verknüpfungsänderungen sind verfügbar."],
  ["Live meters and stored settings are available in read-only mode.","Live-Pegel und gespeicherte Einstellungen können gelesen werden."],
  ["Live meters in read-only mode.","Live-Pegel im Lesemodus."],
  ["This firmware profile is not recognized. Monitoring is available; controls are disabled.","Unbekanntes Firmwareprofil. Die Überwachung ist verfügbar, die Bedienelemente sind gesperrt."],
  ["Changes do not wait for a full synchronization. Refresh reads all device settings only when you request it.","Änderungen warten nicht auf eine vollständige Synchronisierung. Mit „Aktualisieren“ lassen sich alle Geräteeinstellungen neu lesen."],
  ["Server unavailable","Server nicht verfügbar"],
  ["Reading processor state","Prozessorstatus wird gelesen"],
  ["No processors available","Keine Prozessoren verfügbar"],
  ["Check that this browser can reach your DSP server, then retry.","Bitte die Verbindung vom Browser zum DSP-Server prüfen und erneut versuchen."],
  ["Waiting for the server’s channel and capability information.","Warten auf Angaben des Servers zu Kanälen und Funktionen."],
  ["Configured processors will appear here. The page never connects a device automatically.","Hier erscheinen konfigurierte Prozessoren. Die Verbindung zu einem Gerät wird manuell hergestellt."],
  ["Controls are paused until the server is reachable again. Displayed readings may be old.","Die Bedienung pausiert, bis der Server wieder erreichbar ist. Angezeigte Messwerte können veraltet sein."],
  ["Last change: {0} ms","Letzte Änderung: {0} ms"],
  ["Total includes browser, network and response handling. Server time includes queueing and the DSP; their difference is not a pure Wi-Fi measurement.","Die Gesamtdauer umfasst Browser, Netzwerk und Antwortverarbeitung. Die Serverzeit umfasst Warteschlange und DSP. Die Differenz erlaubt keine isolierte WLAN-Messung."],
  ["{0} · {1} channels · local network","{0} · {1} Kanäle · lokales Netzwerk"],
  ["Local network · device disconnected","Lokales Netzwerk · Gerät getrennt"],
  ["Registered {0}.","{0} registriert."],
  ["Select slope","Flankensteilheit wählen"],
  ["Reading crossover…","Frequenzweiche wird gelesen…"],
  ["Checking filters and link groups…","Filter und Kanalgruppen werden geprüft…"],
  ["Crossover settings changed. Review both filters.","Die Frequenzweiche hat sich geändert. Bitte beide Filter prüfen."],
  ["Crossover read back from DSP","Frequenzweiche vom DSP zurückgelesen"],
  ["Unavailable","Nicht verfügbar"],
  ["Reading output crossovers…","Ausgangsweichen werden gelesen…"],
  ["{0} output readbacks unavailable","Rücklesung für {0} Ausgänge nicht verfügbar"],
  ["Overwrite {0} on {1} with the current settings as “{2}”?","{0} auf {1} mit den aktuellen Einstellungen als „{2}“ überschreiben?"],
  ["Load {0} on {1} and replace the current settings?","{0} auf {1} laden und die aktuellen Einstellungen ersetzen?"],
  ["Storing preset…","Preset wird gespeichert…"],
  ["Loading preset…","Preset wird geladen…"],
  ["Stored slot and name could not be confirmed","Gespeicherter Platz und Name konnten nicht bestätigt werden"],
  ["Preset recall response incomplete","Antwort beim Laden des Presets unvollständig"],
  ["{0} confirmed","{0} bestätigt"],
  ["{0} loaded · settings refreshed","{0} geladen · Einstellungen aktualisiert"],
  ["Reading preset snapshot…","Preset-Gerätestand wird gelesen…"],
  ["Snapshot is incomplete","Gerätestand unvollständig"],
  ["Snapshot exported","Gerätestand exportiert"],
  ["Reading channel name…","Kanalname wird gelesen…"],
  ["Stored channel name unavailable","Gespeicherter Kanalname nicht verfügbar"],
  ["Rename {0} on {1} from “{2}” to “{3}”?","{0} auf {1} von „{2}“ in „{3}“ umbenennen?"],
  ["Channel name readback mismatch","Der zurückgelesene Kanalname stimmt nicht überein"],
  ["{0}. Reopen to read the name.","{0}. Zum erneuten Lesen des Namens wieder öffnen."],
  ["Test tone settings are unavailable.","Die Testtoneinstellungen sind nicht verfügbar."],
  ["Choose frequency","Frequenz wählen"],
  ["Unknown source (raw {0})","Unbekannte Quelle (Rohwert {0})"],
  ["Unknown sine selector (raw {0})","Unbekannte Sinusauswahl (Rohwert {0})"],
  ["{0} Hz stored","{0} Hz gespeichert"],
  ["Applying and checking test tone…","Testton wird übernommen und geprüft…"],
  ["Reading test tone…","Testton wird gelesen…"],
  ["Test tone read back from DSP.","Testton vom DSP zurückgelesen."],
  ["Stored test tone settings are read-only.","Gespeicherte Testtoneinstellungen sind nur lesbar."],
  // Session and API diagnostics
  ["The server returned an unreadable response.","Der Server hat eine unlesbare Antwort gesendet."],
  ["Server returned HTTP {0}.","Der Server hat mit HTTP {0} geantwortet."],
  ["The server response timed out.","Zeitüberschreitung beim Warten auf die Serverantwort."],
  ["The server could not be reached.","Der Server ist nicht erreichbar."],
  ["Gain is outside the supported range.","Die Verstärkung liegt außerhalb des unterstützten Bereichs."],
  ["Gain resolution is unavailable.","Die Schrittweite der Verstärkung ist unbekannt."],
  ["Gain direction must be one step.","Die Verstärkung kann nur schrittweise geändert werden."],
  ["Select a device first.","Zuerst ein Gerät auswählen."],
  ["Link read superseded","Eine neuere Abfrage der Kanalgruppen liegt vor"],
  ["Link groups unavailable","Kanalgruppen nicht verfügbar"],
  ["Processor unavailable","Prozessor nicht verfügbar"],
  ["Processor changed during the request","Der Prozessor wurde während der Anfrage gewechselt"],
  ["Processor is unavailable for editing","Der Prozessor ist für Änderungen nicht verfügbar"],
  ["Read the current settings before editing","Vor der Bearbeitung die aktuellen Einstellungen lesen"],
  ["Settings changed. Review the current settings before retrying.","Die Einstellungen haben sich geändert. Vor einem neuen Versuch die aktuellen Werte prüfen."],
  ["Processor changed during crossover read","Der Prozessor wurde beim Lesen der Weiche gewechselt"],
  ["The managed device registry is unavailable.","Die Geräteverwaltung ist nicht verfügbar."],
  ["Another operation is in progress.","Ein anderer Vorgang läuft."],
  ["Enter a device ID.","Eine Geräte-ID eingeben."],
  ["The registry returned an incomplete registration.","Die Geräteverwaltung hat eine unvollständige Registrierung gemeldet."],
  ["Device list is unavailable.","Die Geräteliste ist nicht verfügbar."],
  ["The selected device returned incomplete state.","Das ausgewählte Gerät hat einen unvollständigen Status gemeldet."],
  ["The processor instance changed. Previous drafts were cleared.","Der Prozessor wurde ersetzt. Bisherige Entwürfe wurden verworfen."],
  ["Meter data belongs to another device.","Die Pegeldaten stammen von einem anderen Gerät."],
  ["The selected processor was removed. Select a current processor.","Der ausgewählte Prozessor wurde entfernt. Bitte einen verfügbaren Prozessor wählen."],
  ["The full snapshot is not READY yet.","Der vollständige Gerätestand ist noch nicht bereit."],
  ["Full device snapshot refreshed.","Vollständiger Gerätestand aktualisiert."],
  ["Another operation is busy. Please wait briefly.","Ein anderer Vorgang läuft. Bitte kurz warten."],
  ["This control is unavailable. Check connection, capabilities and recovery status.","Dieses Bedienelement ist gesperrt. Bitte Verbindung, unterstützte Funktionen und Wiederherstellungsstatus prüfen."],
  ["Enter a valid value within the supported range.","Einen gültigen Wert im unterstützten Bereich eingeben."],
  ["Newer state arrived while checking this edit. Review the current value.","Während der Prüfung wurde ein neuer Gerätestand empfangen. Bitte den aktuellen Wert prüfen."],
  ["The device disconnected before the write.","Die Geräteverbindung wurde vor dem Schreiben getrennt."],
  ["This value changed elsewhere. Review the current value and try again.","Der Wert wurde anderweitig geändert. Bitte den aktuellen Wert prüfen und erneut versuchen."],
  ["This control is unavailable with the current live connection or firmware capabilities.","Dieses Bedienelement ist mit der aktuellen Verbindung oder Firmware nicht verfügbar."],
  ["This value changed elsewhere. Your command was not sent. Review the current value before trying again.","Der Wert wurde anderweitig geändert. Der Befehl wurde nicht gesendet. Vor einem neuen Versuch den aktuellen Wert prüfen."],
  ["Fresh device readback verified.","Aktuelle Rücklesung vom Gerät bestätigt."],
  ["ACK only — value has not been read back.","ACK erhalten. Der Wert wurde nicht zurückgelesen."],
  ["The write was rejected before transmission.","Der Schreibvorgang wurde vor der Übertragung abgewiesen."],
  ["Outcome uncertain. Reconnect if needed, then refresh before another write.","Ergebnis ungewiss. Bei Bedarf erneut verbinden und vor dem nächsten Schreiben aktualisieren."],
  ["The write outcome is unknown. Do not retry; reconnect if needed, then refresh.","Das Schreibergebnis ist unbekannt. Vor einem neuen Versuch bei Bedarf erneut verbinden und aktualisieren."],
  ["Unrecognized write outcome.","Unbekanntes Schreibergebnis."],
  ["Invalid ACK outcome.","Ungültige ACK-Antwort."],
  ["Requested readback was not verified.","Die angeforderte Rücklesung wurde nicht bestätigt."],
  ["Readback confirmation is incomplete.","Die Rücklesebestätigung ist unvollständig."],
  ["Rejection has uncertain transmission.","Bei der Ablehnung blieb der Übertragungsstatus ungewiss."],
  ["Device readback verified.","Rücklesung vom Gerät bestätigt."],
  ["ACK received without readback.","ACK erhalten. Der Wert wurde nicht zurückgelesen."],
  ["Changed elsewhere","Anderweitig geändert"],
  ["Channel is linked","Der Kanal ist verknüpft"],
  // Server write outcomes and form validation
  ["synchronizing","wird synchronisiert"],
  ["degraded","unvollständig"],
  ["disconnected","getrennt"],
  ["server {0} ms","Server {0} ms"],
  ["The parameter operation limit is full (65 admitted writes).","Die Warteschlange für Schreibvorgänge ist voll (65 zugelassene Vorgänge)."],
  ["The DSP acknowledged the write, but fresh readback was superseded.","Der DSP hat das Schreiben bestätigt. Eine neuere Rücklesung hat die Prüfung unterbrochen."],
  ["A newer queued write superseded this write before transmission.","Ein neuerer Schreibauftrag hat diesen Auftrag vor der Übertragung ersetzt."],
  ["The DSP acknowledged the write, but readback found other DSP work.","Der DSP hat das Schreiben bestätigt. Beim Rücklesen war der DSP anderweitig beschäftigt."],
  ["The write was acknowledged, but readback admission was rejected.","Der Schreibvorgang wurde quittiert. Die Rücklesung wurde abgewiesen."],
  ["The DSP command queue rejected the write before transmission.","Die DSP-Warteschlange hat den Schreibvorgang vor der Übertragung abgewiesen."],
  ["The DSP session changed before transmission.","Die DSP-Sitzung hat sich vor der Übertragung geändert."],
  ["A parameter write request is required.","Eine Schreibanforderung für den Parameter fehlt."],
  ["Channel and parameter are required.","Kanal und Parameter sind erforderlich."],
  ["The DSP is disconnected.","Die Verbindung zum DSP ist getrennt."],
  ["The DSP firmware identity is not recognized.","Die Firmwarekennung des DSP ist unbekannt."],
  ["This parameter has no supported write mapping.","Das Schreiben dieses Parameters wird nicht unterstützt."],
  ["USB gain writes require fresh DSP readback.","Änderungen der Verstärkung über USB erfordern eine neue Rücklesung vom DSP."],
  ["This parameter has no confirmed readback mapping.","Für diesen Parameter ist keine bestätigte Rücklesung verfügbar."],
  ["The DSP acknowledged the write; readback was not requested.","Der DSP hat das Schreiben quittiert. Eine Rücklesung wurde nicht angefordert."],
  ["The DSP acknowledged the write, but the connection changed before verification.","Der DSP hat das Schreiben quittiert. Vor der Prüfung hat sich die Verbindung geändert."],
  ["The DSP acknowledged the write, but the connection changed during verification.","Der DSP hat das Schreiben quittiert. Während der Prüfung hat sich die Verbindung geändert."],
  ["The readback did not establish a fresh DSP receive revision.","Die Rücklesung hat keinen neuen Empfangsstand des DSP bestätigt."],
  ["Fresh DSP readback differs from the normalized requested value.","Der neu vom DSP gelesene Wert weicht vom normalisierten Sollwert ab."],
  ["The DSP acknowledged the write and fresh readback matches the normalized value.","Der DSP hat das Schreiben quittiert. Der neu gelesene Wert stimmt mit dem normalisierten Wert überein."],
  ["The DSP acknowledged the compact write and confirmed the setting and link bank.","Der DSP hat das Schreiben quittiert und die Einstellung sowie die Kanalgruppen bestätigt."],
  ["The interactive write was rejected before transmission: {0}","Der interaktive Schreibvorgang wurde vor der Übertragung abgewiesen: {0}"],
  ["The DSP acknowledged the write, but fresh readback failed: {0}","Der DSP hat das Schreiben quittiert. Die Rücklesung ist fehlgeschlagen: {0}"],
  ["The write may have reached the DSP; no acknowledgement was established: {0}","Der Schreibauftrag kann den DSP erreicht haben. Die Quittierung fehlt: {0}"],
  ["Enter a value.","Bitte einen Wert eingeben."],
  ["Use 1–8 printable ASCII characters.","1 bis 8 druckbare ASCII-Zeichen verwenden."],
  ["Use 1–14 printable ASCII characters.","1 bis 14 druckbare ASCII-Zeichen verwenden."],
  ["Enter a number.","Bitte eine Zahl eingeben."],
  ["Minimum: {0}.","Mindestwert: {0}."],
  ["Maximum: {0}.","Höchstwert: {0}."],
  ["Choose a value in steps of {0}.","Bitte einen Wert in Schritten von {0} wählen."],
  // Names
  ["Enter a name containing at least one non-space character.","Bitte einen Namen mit mindestens einem sichtbaren Zeichen eingeben."],
  // Readback errors
  ["Test tone readback failed","Testton konnte nicht zurückgelesen werden"],
  ["Link readback failed","Kanalgruppen konnten nicht zurückgelesen werden"],
  ["Crossover readback failed","Frequenzweiche konnte nicht zurückgelesen werden"],
  // Pending crossover reads
  ["Reading…","Wird gelesen…"],
  ["Crossover read superseded","Eine neuere Abfrage der Frequenzweiche liegt vor"],
]);

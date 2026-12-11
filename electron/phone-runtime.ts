import {app} from 'electron';
import fs from 'fs';
import path from 'path';
import {PhoneManager} from './phone';
import {openPhoneBridge} from './phone-bridge';
import {getSdkRoot} from './config';
let manager:PhoneManager|undefined;
function settingsFile(){return path.join(app.getPath('userData'),'phone-tools.json');}
export function phoneManager(){
  if(!manager){
    let adbPath:string|undefined;
    try{
      const raw=JSON.parse(fs.readFileSync(settingsFile(),'utf8'));
      // Backward compat: old settings had {adb,scrcpy}. Keep adb only; scrcpy is no longer used.
      if(raw && typeof raw.adb==='string' && raw.adb) adbPath=raw.adb;
    }catch{}
    const adb=adbPath || path.join(getSdkRoot(),'platform-tools',process.platform==='win32'?'adb.exe':'adb');
    manager=new PhoneManager(adb, path.join(app.getPath('downloads'),'AEM Transfer'));
  }
  return manager;
}
export function configurePhoneAdb(selectedPath:string){
  const resolved=String(selectedPath||'').trim();
  if(!resolved) throw new Error('Select an ADB executable or a platform-tools directory.');
  let adb=resolved;
  try { if(fs.statSync(resolved).isDirectory()) adb=path.join(resolved, process.platform==='win32'?'adb.exe':'adb'); } catch {}
  if(!fs.existsSync(adb)) throw new Error('The selected path does not contain an adb executable.');
  phoneManager().configure(adb);
  fs.writeFileSync(settingsFile(),JSON.stringify({adb}),{mode:0o600});
  return phoneManager().status();
}
export async function startPhoneBridge(serial:string, pkg?:string){
  return phoneManager().start(serial, pkg, (s, _adb, m) => openPhoneBridge(s, _adb, m));
}
export function stopPhone(){manager?.stop();}

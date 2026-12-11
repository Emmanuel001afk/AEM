import fs from 'fs';
import path from 'path';
import { execFile, type ChildProcess } from 'child_process';
import { promisify } from 'util';
import { createHash, randomUUID } from 'crypto';
import { pipeline } from 'stream/promises';
import yazl from 'yazl';
const exec = promisify(execFile);
export interface PhoneDevice {serial:string;state:string;model:string}
export interface PhoneStatus {running:boolean;serial:string|null;error:string|null;bridgeAvailable:boolean;adbAvailable:boolean;progress:{phase:string;completed:number;total:number;message:string}}
export type ScreenSession = { stop: () => void; stopped: Promise<void>; getError: () => string | null };
export function parseDevices(text:string):PhoneDevice[]{
  return text.split(/\r?\n/).filter(l=>l.trim()&&!l.startsWith('List ')&&!l.startsWith('*')).flatMap(l=>{
    const [serial,state,...detail]=l.trim().split(/\s+/);
    if(!serial||!state||serial.startsWith('emulator-'))return [];
    return [{serial,state,model:detail.find(x=>x.startsWith('model:'))?.slice(6).replace(/_/g,' ')||serial}];
  });
}
export function packageId(value:string):string {
  if(typeof value!=='string'||!/^[A-Za-z]\w*(\.[A-Za-z]\w*)+$/.test(value))throw new Error('Invalid Android package identity');return value;
}
export function remoteFile(value:string):string {
  if(typeof value!=='string'||value.length>4096||!/^\/(sdcard|storage\/emulated\/0|data\/app)\/[A-Za-z0-9_./ ~+@=,()-]+$/.test(value)||value.split('/').includes('..'))throw new Error('Only accessible shared-storage files or installed package files may be read');return value;
}
const quote=(value:string)=>`'${remoteFile(value)}'`;
export async function hashFile(file:string):Promise<string>{const h=createHash('sha256');for await(const c of fs.createReadStream(file))h.update(c);return h.digest('hex');}
/** Uses Android's existing RSA/TLS authorization. Never enables insecure adb tcpip or bypasses device consent. */
export class PhoneManager {
  private session:ScreenSession|null=null;
  private sessionSerial:string|null=null;
  private error:string|null=null;
  private busy=false;
  private progress={phase:'idle',completed:0,total:0,message:''};
  private adb:string;
  private downloads:string;
  constructor(adb:string, scrcpyOrDownloads:string|null, downloadsLegacy?:string){
    // Backward compat: old signature was (adb, scrcpyPath|null, downloads). scrcpy is no longer used.
    if(downloadsLegacy===undefined){ this.adb=adb; this.downloads=typeof scrcpyOrDownloads==='string'?scrcpyOrDownloads:''; }
    else { this.adb=adb; this.downloads=downloadsLegacy; }
  }
  configure(adb:string){if(this.session||this.busy)throw new Error('Stop the phone session and transfer before changing ADB settings');this.adb=adb;}
  adbPath(){return this.adb;}
  private async command(args:string[],timeout=30000){ 
    if(!fs.existsSync(this.adb))throw new Error('ADB is not available. Install Android platform-tools (the emulator SDK includes them) or configure an ADB path. No external screen-mirroring tool is required.');
    const {stdout}=await exec(this.adb,args,{timeout,maxBuffer:8*1024**2,windowsHide:true});return stdout;
  }
  private async commandBinary(args:string[],timeout=30000):Promise<Buffer>{
    if(!fs.existsSync(this.adb))throw new Error('ADB is not available. Install Android platform-tools (the emulator SDK includes them) or configure an ADB path. No external screen-mirroring tool is required.');
    const {stdout}=await exec(this.adb,args,{timeout,maxBuffer:16*1024**2,windowsHide:true,encoding:'buffer' as any});
    return Buffer.isBuffer(stdout)?stdout:Buffer.from(stdout as any);
  }
  async devices(){return parseDevices(await this.command(['devices','-l']));}
  async authorize(serial:string){
    const device=(await this.devices()).find(d=>d.serial===serial);
    if(!device||device.state!=='device')throw new Error(device?.state==='unauthorized'?'Unlock the phone and approve its USB debugging fingerprint.':'Phone is disconnected/offline. Reconnect and authorize it.');
  }
  status():PhoneStatus{
    const adbAvailable=fs.existsSync(this.adb);
    return {running:!!this.session,serial:this.sessionSerial,error:this.error,progress:this.progress,bridgeAvailable:adbAvailable,adbAvailable};
  }
  async start(serial:string, pkg?:string, createSession?: (serial:string, adb:string, manager:PhoneManager) => Promise<ScreenSession>){
    if(this.session)throw new Error('A phone display session is already active');
    await this.authorize(serial);
    if(pkg){
      packageId(pkg);
      const result=await this.command(['-s',serial,'shell',`monkey -p ${pkg} -c android.intent.category.LAUNCHER 1`]);
      if(!/Events injected: 1/.test(result))throw new Error('The phone could not launch this package. Install it on the phone and check its launcher/permissions.');
    }
    if(!createSession)throw new Error('AEM screen bridge is not available in this runtime.');
    const session=await createSession(serial,this.adb,this);
    this.session=session;this.sessionSerial=serial;this.error=null;
    void session.stopped.then(()=>{ if(this.session===session){ this.session=null; this.sessionSerial=null; const e=session.getError(); if(e) this.error=e; } });
    return this.status(); // bridge window opened; frames flow asynchronously
  }
  stop(){ this.session?.stop(); return this.status(); }
  async listApps(serial:string){await this.authorize(serial);const out=await this.command(['-s',serial,'shell','pm list packages -3']);return out.split(/\r?\n/).filter(l=>l.startsWith('package:')).map(l=>l.slice(8).trim()).filter(p=>/^[\w.]+$/.test(p));}
  async screenSize(serial:string):Promise<{w:number;h:number}>{
    const out=await this.command(['-s',serial,'shell','wm size'],10000).catch(()=>'');
    // Examples: "Physical size: 1080x2400" or "Override size: ..."
    const match=[...out.matchAll(/(\d{2,5})x(\d{2,5})/g)].map(m=>({w:Number(m[1]),h:Number(m[2])})).pop();
    if(match&&match.w>0&&match.h>0) return match;
    const rot=await this.command(['-s',serial,'shell','dumpsys window displays'],10000).catch(()=>'');
    const m=rot.match(/cur=(\d{2,5})x(\d{2,5})/);
    if(m) return {w:Number(m[1]),h:Number(m[2])};
    throw new Error('Could not determine the phone screen size.');
  }
  async screencap(serial:string):Promise<Buffer>{
    return this.commandBinary(['-s',serial,'exec-out','screencap','-p'],15000);
  }
  async inputTap(serial:string,x:number,y:number){
    const X=Math.round(x),Y=Math.round(y); if(!Number.isFinite(X)||!Number.isFinite(Y)||X<0||Y<0) throw new Error('Invalid tap coordinates');
    await this.command(['-s',serial,'shell','input','tap',String(X),String(Y)],5000);
  }
  async inputSwipe(serial:string,x1:number,y1:number,x2:number,y2:number,durationMs:number){
    const n=[x1,y1,x2,y2,durationMs].map(v=>Math.round(v));
    if(n.some(v=>!Number.isFinite(v)||v<0)) throw new Error('Invalid swipe coordinates');
    await this.command(['-s',serial,'shell','input','swipe',String(n[0]),String(n[1]),String(n[2]),String(n[3]),String(n[4])],10000);
  }
  async inputKey(serial:string,key:string){
    // Strict allowlist: only known Android keyevent names/codes.
    const allowed=/^(KEYCODE_[A-Z0-9_]+|[0-9]{1,3})$/;
    if(!allowed.test(key)) throw new Error('Unsupported key event');
    const safeKeys=new Set(['KEYCODE_BACK','KEYCODE_HOME','KEYCODE_APP_SWITCH','KEYCODE_ENTER','KEYCODE_DEL','KEYCODE_TAB','KEYCODE_ESCAPE','KEYCODE_DPAD_UP','KEYCODE_DPAD_DOWN','KEYCODE_DPAD_LEFT','KEYCODE_DPAD_RIGHT','KEYCODE_DPAD_CENTER','KEYCODE_PAGE_UP','KEYCODE_PAGE_DOWN','KEYCODE_MOVE_HOME','KEYCODE_MOVE_END','KEYCODE_FORWARD_DEL','KEYCODE_VOLUME_UP','KEYCODE_VOLUME_DOWN','KEYCODE_MUTE','KEYCODE_MEDIA_PLAY_PAUSE','KEYCODE_MEDIA_NEXT','KEYCODE_MEDIA_PREVIOUS','KEYCODE_POWER','KEYCODE_SLEEP','KEYCODE_WAKEUP','KEYCODE_SOFT_LEFT','KEYCODE_SOFT_RIGHT','KEYCODE_MENU','KEYCODE_NOTIFICATION','KEYCODE_SEARCH']);
    if(key.startsWith('KEYCODE_') && !safeKeys.has(key)) throw new Error('Unsupported key event');
    await this.command(['-s',serial,'shell','input','keyevent',key],5000);
  }
  async inputText(serial:string,text:string){
    // adb shell input text only supports a limited ASCII subset; spaces must be %s.
    // We accept a conservative safe subset to avoid shell/adb injection and encoding ambiguity.
    if(typeof text!=='string'||text.length===0||text.length>200) throw new Error('Invalid input text');
    if(!/^[A-Za-z0-9 .,_\-@:\/+]+$/.test(text)) throw new Error('Only basic ASCII text (letters, numbers, spaces, and .,_-@:/+) is supported by the AEM screen bridge input.');
    const encoded=text.replace(/%/g,'%25').replace(/ /g,'%s');
    await this.command(['-s',serial,'shell','input','text',encoded],10000);
  }
  private async remoteHash(serial:string,file:string){
    const out=await this.command(['-s',serial,'shell',`toybox sha256sum ${quote(file)}`],120000);
    const hash=out.match(/^([a-fA-F0-9]{64})\s/)?.[1]?.toLowerCase();
    if(!hash)throw new Error('Phone SHA-256 verification unavailable; transfer is not marked complete');return hash;
  }
  private async pullVerified(serial:string,remote:string,local:string){
    const before=await this.remoteHash(serial,remote);
    await this.command(['-s',serial,'pull',remote,local],10*60*1000);
    if(await hashFile(local)!==before||await this.remoteHash(serial,remote)!==before)throw new Error('Phone file changed or SHA-256 mismatch');
  }
  private async transfer<T>(message:string,fn:()=>Promise<T>):Promise<T>{
    if(this.busy)throw new Error('A phone transfer is already in progress');this.busy=true;this.progress={phase:'transferring',completed:0,total:1,message};
    try{const result=await fn();this.progress={...this.progress,phase:'complete',completed:this.progress.total};return result;}
    catch(e:any){this.progress={...this.progress,phase:'failed',message:e.message};throw e;}finally{this.busy=false;}
  }
  async pull(serial:string,remote:string){return this.transfer('Receiving and verifying file',async()=>{
    await this.authorize(serial);remoteFile(remote);await fs.promises.mkdir(this.downloads,{recursive:true});
    const output=path.join(this.downloads,`${randomUUID()}-${path.basename(remote).replace(/[^\w.-]/g,'_')}`);
    try{await this.pullVerified(serial,remote,output+'.part');await fs.promises.rename(output+'.part',output);return {path:output,sha256:await hashFile(output)};}
    finally{await fs.promises.rm(output+'.part',{force:true});}
  });}
  async push(serial:string,local:string){return this.transfer('Sending and verifying file',async()=>{
    await this.authorize(serial);if(!fs.statSync(local).isFile())throw new Error('Select a regular file');
    const remote=`/sdcard/Download/AEM-Transfer/${randomUUID()}-${path.basename(local).replace(/[^\w.-]/g,'_')}`;
    const hash=await hashFile(local);await this.command(['-s',serial,'shell','mkdir -p /sdcard/Download/AEM-Transfer']);
    try{
      await this.command(['-s',serial,'push',local,remote+'.part'],10*60*1000);
      if(await this.remoteHash(serial,remote+'.part')!==hash)throw new Error('SHA-256 mismatch; file not published on phone');
      await this.command(['-s',serial,'shell',`mv ${quote(remote+'.part')} ${quote(remote)}`]);return {path:remote,sha256:hash};
    }finally{await this.command(['-s',serial,'shell',`rm -f ${quote(remote+'.part')}`]).catch(()=>{});}
  });}
  async exportPackage(serial:string,pkg:string){return this.transfer('Exporting installed base and split APKs',async()=>{
    await this.authorize(serial);packageId(pkg);
    const out=await this.command(['-s',serial,'shell',`pm path ${pkg}`]);
    const paths=out.split(/\r?\n/).filter(l=>l.startsWith('package:')).map(l=>remoteFile(l.slice(8).trim()));
    if(!paths.length||paths.length>512)throw new Error('Package components inaccessible or invalid count');
    await fs.promises.mkdir(this.downloads,{recursive:true});const dir=await fs.promises.mkdtemp(path.join(this.downloads,'.export-'));
    const output=path.join(this.downloads,`${pkg}-${randomUUID()}.apks`);
    try{
      this.progress.total=paths.length;
      const hashes:Record<string,string>={};
      for(let i=0;i<paths.length;i++){const local=path.join(dir,`component-${i}.apk`);await this.pullVerified(serial,paths[i],local);hashes[path.basename(local)]=await hashFile(local);this.progress.completed=i+1;}
      const after=await this.command(['-s',serial,'shell',`pm path ${pkg}`]);if(after!==out)throw new Error('Application updated during export; retry');
      const zip=new yazl.ZipFile();
      for(const name of Object.keys(hashes))zip.addFile(path.join(dir,name),name);
      zip.addBuffer(Buffer.from(JSON.stringify({packageIdentity:pkg,sha256:hashes,notice:'Package files only; no app data, ownership, DRM or account entitlements transferred.'},null,2)),'aem-package.json');
      const writing=pipeline(zip.outputStream,fs.createWriteStream(output+'.part',{flags:'wx'}));zip.end();await writing;
      await fs.promises.rename(output+'.part',output);return {path:output,sha256:await hashFile(output),components:paths.length};
    }finally{await fs.promises.rm(dir,{recursive:true,force:true});await fs.promises.rm(output+'.part',{force:true});}
  });}
}

import { contextBridge, ipcRenderer } from 'electron';

const api = {
  onFrame: (cb: (frame: { dataUrl: string; width: number; height: number; ts: number }) => void) => {
    const h = (_: any, frame: any) => cb(frame);
    ipcRenderer.on('bridge:frame', h);
    return () => ipcRenderer.removeListener('bridge:frame', h);
  },
  onState: (cb: (state: { message: string; error?: string }) => void) => {
    const h = (_: any, state: any) => cb(state);
    ipcRenderer.on('bridge:state', h);
    return () => ipcRenderer.removeListener('bridge:state', h);
  },
  input: (event: any) => ipcRenderer.invoke('aem:bridge:input', event),
  info: () => ipcRenderer.invoke('aem:bridge:info'),
  close: () => ipcRenderer.invoke('aem:bridge:close'),
};

contextBridge.exposeInMainWorld('aemBridge', api);

declare global {
  interface Window { aemBridge: typeof api; }
}

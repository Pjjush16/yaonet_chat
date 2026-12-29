import json,os,hashlib,shutil
RAW='/tmp/asr2/raw'; SITE='/tmp/asr2/site'
idx=json.load(open('/tmp/idx.json'))
SLICE=20971520
if os.path.isdir(SITE): shutil.rmtree(SITE)
os.makedirs(SITE+'/asr')
out={"tiny":{},"shared":{},"whisper":{},"tiny_count":0,"sherpa":{}}
bad=[]
def emit(src,dstdir,dstname,meta_size=None):
    d=os.path.join(SITE,'asr',dstdir); os.makedirs(d,exist_ok=True)
    size=os.path.getsize(src); h=hashlib.sha256()
    parts=(size+SLICE-1)//SLICE
    with open(src,'rb') as f:
        for k in range(parts):
            chunk=f.read(SLICE)
            open(os.path.join(d,'%s.p%03d'%(dstname,k)),'wb').write(chunk); h.update(chunk)
    js={"file":dstname,"size":size,"slice":SLICE,"parts":parts,"sha256":h.hexdigest()}
    open(os.path.join(d,dstname+'.json'),'w').write(json.dumps(js,separators=(',',':')))
    if meta_size and meta_size!=size: bad.append((dstname,size,meta_size))
    return {"size":size,"parts":parts}
for pack,v in idx['tiny'].items():
    emit(os.path.join(RAW,pack+'.tzf.gz'),'tiny-'+pack,pack+'.tzf.gz',v['size'])
    out["tiny"][pack]={"id":"tiny-"+pack,"name":pack+'.tzf.gz',"size":os.path.getsize(os.path.join(RAW,pack+'.tzf.gz')),"parts":(os.path.getsize(os.path.join(RAW,pack+'.tzf.gz'))+SLICE-1)//SLICE}
out["tiny_count"]=len(out["tiny"])
for f in ['silero_vad.onnx.gz','tinypar.tpar.gz','tinylid.bin.gz']:
    r=emit(os.path.join(RAW,f),'tiny-shared',f, idx['shared'].get(f,{}).get('size') if idx['shared'].get(f,{}).get('size',0)>1000 else None)
    out["shared"][f]={"id":"tiny-shared","size":r["size"],"parts":r["parts"]}
WM={'encoder.int8.onnx':'whisper-encoder.int8.onnx','decoder.int8.onnx':'whisper-decoder.int8.onnx','tokens.txt':'whisper-tokens.txt'}
for dst,src in WM.items():
    r=emit(os.path.join(RAW,src),'whisper',dst, idx['whisper'].get(dst,{}).get('size'))
    out["whisper"][dst]={"id":"whisper","size":r["size"],"parts":r["parts"]}
for sid in ['bien','zh','en']:
    out["sherpa"][sid]={}
    for dst in ['encoder.int8.onnx','decoder.onnx','joiner.int8.onnx','tokens.txt']:
        r=emit(os.path.join(RAW,sid+'-'+dst),sid,dst, idx['sherpa'].get(sid,{}).get(dst,{}).get('size'))
        out["sherpa"][sid][dst]={"size":r["size"],"parts":r["parts"]}
open(SITE+'/asr/index.json','w').write(json.dumps(out,indent=1,ensure_ascii=False))
n=sum(len(fs) for _,_,fs in os.walk(SITE))
print('files on disk:',n)
print('size mismatches:',bad)

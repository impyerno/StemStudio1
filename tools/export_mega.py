"""Export MIT-licensed Mega 53 (official v1.0.21): one encoder, 53 independent mask heads.
The host owns the STFT/iSTFT. Dynamic int8 weights reduce disk footprint.
No external inference service or user audio. See ZFTurbo's MIT confirmation in issue #245.
"""
import argparse,gc,hashlib,json,pathlib,torch,yaml,numpy as np,onnxruntime as ort
from torch import nn
from onnxruntime.quantization import quantize_dynamic,QuantType
from models.bs_roformer.bs_roformer import BSRoformer
p=argparse.ArgumentParser();p.add_argument('--config',default='full.yaml');p.add_argument('--checkpoint',default='full.ckpt');p.add_argument('--out',default='mega_models');p.add_argument('--names',nargs='*');p.add_argument('--samples',type=int,default=44032);p.add_argument('--verify',action='store_true');a=p.parse_args()
N=a.samples;T=N//512+1;torch.set_num_threads(2);torch.set_num_interop_threads(1)
c=yaml.full_load(open(a.config));names=c['training']['instruments'];assert len(names)==53 and len(set(names))==53
cfg=c['model'];cfg['num_stems']=1;cfg['flash_attn']=False
m=BSRoformer(**cfg).eval();all_state=torch.load(a.checkpoint,map_location='cpu',weights_only=True,mmap=True)
common={k:v for k,v in all_state.items() if not k.startswith('mask_estimators.')}
def state_for(i): return dict(common,**{k.replace(f'mask_estimators.{i}.','mask_estimators.0.',1):v for k,v in all_state.items() if k.startswith(f'mask_estimators.{i}.')})
m.load_state_dict(state_for(0),strict=True)
class Shared(nn.Module):
 def __init__(self,m):super().__init__();self.band_split=m.band_split;self.layers=m.layers;self.final_norm=m.final_norm
 def forward(self,x):
  x=self.band_split(x)
  for time,freq in self.layers:
   x=x.permute(0,2,1,3); b,f,t,d=x.shape;x=time(x.reshape(b*f,t,d)).reshape(b,f,t,d).permute(0,2,1,3)
   x=freq(x.reshape(b*t,f,d)).reshape(b,t,f,d)
  return self.final_norm(x)
out=pathlib.Path(a.out);out.mkdir(parents=True,exist_ok=True)
def opt():
 o=ort.SessionOptions();o.intra_op_num_threads=2;o.inter_op_num_threads=1;o.enable_cpu_mem_arena=False;o.enable_mem_pattern=False;return o

def export(model,x,file,ins,outs,dynamic=False):
 tmp=file.with_suffix('.fp32.onnx')
 torch.onnx.export(model,x,str(tmp),opset_version=17,input_names=[ins],output_names=[outs],dynamo=False,do_constant_folding=True,dynamic_axes={ins:{1:'time'},outs:{1:'time'}} if dynamic else None)
 quantize_dynamic(tmp,file,weight_type=QuantType.QInt8,op_types_to_quantize=['MatMul','Gemm'],per_channel=True,extra_options={'MatMulConstBOnly':True});tmp.unlink()

def sha(file):return hashlib.sha256(file.read_bytes()).hexdigest()
core=Shared(m).eval(); x=torch.randn(1,T,4100,generator=torch.Generator().manual_seed(7))*.05
with torch.no_grad():
 z=core(x); print('latent',tuple(z.shape),flush=True)
 enc=out/'encoder.onnx'
 if not enc.is_file(): export(core,x,enc,'spectrogram','latent')
 for name in (a.names or names):
  i=names.index(name);m.load_state_dict(state_for(i),strict=True);h=m.mask_estimators[0].eval();file=out/(name+'.onnx')
  if not file.is_file():export(h,z,file,'latent','mask',True)
  if a.verify or name in ('accordion','clarinet'):
   sess=ort.InferenceSession(str(file),opt(),providers=['CPUExecutionProvider']);res=sess.run(None,{'latent':z.numpy()})[0];ref=h(z).numpy();assert np.isfinite(res).all() and res.shape==ref.shape
   similarity=np.linalg.norm(res-ref)/(np.linalg.norm(ref)+1e-8);print(name,'relative quant error',float(similarity),flush=True);assert similarity<0.25
   del sess
  print('READY',name,file.stat().st_size,flush=True);gc.collect()
 models={f.stem:{'size':f.stat().st_size,'sha256':sha(f)} for f in out.glob('*.onnx')}
 (out/'manifest.json').write_text(json.dumps({'samples':N,'hop':512,'fft':2048,'frames':T,'names':names,'models':models},indent=2))
 if not a.names:assert set(models)==set(names)|{'encoder'},set(names)-set(models)
 print('asset total bytes',sum(m['size'] for m in models.values()),flush=True)

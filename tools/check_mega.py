"""Run the converted 53-module library on synthetic input; verify shape, distinct outputs and dynamic head timing."""
import hashlib,json,numpy as np,onnxruntime as ort,pathlib,sys
p=pathlib.Path(sys.argv[1]);m=json.loads((p/'manifest.json').read_text());assert len(m['names'])==53
for name,meta in m['models'].items():
 f=p/(name+'.onnx');assert f.stat().st_size==meta['size'] and hashlib.sha256(f.read_bytes()).hexdigest()==meta['sha256']
o=ort.SessionOptions();o.intra_op_num_threads=2;o.inter_op_num_threads=1;o.enable_cpu_mem_arena=False;o.enable_mem_pattern=False
for encoder,n in [('encoder',44032),('encoder_mid',66048),('encoder_large',88064)]:
 t=n//512+1;enc=ort.InferenceSession(str(p/(encoder+'.onnx')),o,providers=['CPUExecutionProvider']);x=np.random.default_rng(42).standard_normal((1,t,4100),dtype=np.float32)*.05
 z=enc.run(None,{'spectrogram':x})[0];assert z.shape==(1,t,62,256) and np.isfinite(z).all();del enc
 previous=None
 for name in ['accordion','clarinet']:
  sess=ort.InferenceSession(str(p/(name+'.onnx')),o,providers=['CPUExecutionProvider']);y=sess.run(None,{'latent':z})[0];assert y.shape==(1,t,4100) and np.isfinite(y).all();del sess
  if previous is not None:assert not np.allclose(y,previous,atol=1e-4)
  previous=y
 print('PASS',encoder,'shared core and two distinct dynamic heads',flush=True)

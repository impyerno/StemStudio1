"""Compare the old and new mask-session schedules with the same real model
and four deterministic feature blocks. Encoder time omitted equally in both.
Not a phone benchmark; reports output agreement and head-stage wall time."""
import pathlib,sys,time,json,gc
import numpy as np
import onnxruntime as ort
p=pathlib.Path(sys.argv[1])
opts=ort.SessionOptions()
opts.intra_op_num_threads=2
opts.inter_op_num_threads=1
opts.enable_cpu_mem_arena=False
opts.enable_mem_pattern=False
def session(name):
    return ort.InferenceSession(str(p/(name+".onnx")),opts,providers=["CPUExecutionProvider"])
t=87
rng=np.random.default_rng(42)
enc=session("encoder")
features=[enc.run(None,{"spectrogram":rng.normal(0,.05,(1,t,4100)).astype(np.float32)})[0] for _ in range(4)]
del enc
gc.collect()
names=["accordion","clarinet"]
def run(batched):
    outputs={}
    loads=0
    start=time.monotonic()
    if batched:
        for name in names:
            head=session(name);loads+=1
            for i,z in enumerate(features):
                outputs[i,name]=head.run(None,{"latent":z})[0]
            del head
    else:
        for i,z in enumerate(features):
            for name in names:
                head=session(name);loads+=1
                outputs[i,name]=head.run(None,{"latent":z})[0]
                del head
    return outputs,round(time.monotonic()-start,3),loads
old,a,x=run(False)
gc.collect()
new,b,y=run(True)
for k in old:
    np.testing.assert_allclose(old[k],new[k],rtol=1e-5,atol=1e-6)
report={"old_head_seconds":a,"batch_head_seconds":b,"old_head_loads":x,"batch_head_loads":y,"identical_masks":True,"note":"desktop synthetic features, excludes shared encoder; not phone or full-song speed"}
print(json.dumps(report),flush=True)
pathlib.Path("batch-benchmark.json").write_text(json.dumps(report,indent=2))

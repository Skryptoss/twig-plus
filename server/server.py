"""Private single-user video enhancement API. Run one uvicorn worker."""
from fastapi import FastAPI, Header, HTTPException, Depends
from fastapi.responses import FileResponse
from pydantic import BaseModel
from pathlib import Path
from urllib.parse import quote
from fractions import Fraction
import secrets, threading, subprocess, shutil, uuid, json, time, httpx

ROOT = Path(__file__).resolve().parent
AI = Path("/mnt/c/TwigPlus/AI/RealESRGAN")
STORE = Path("/mnt/c/TwigPlus/Server/jobs")
STORE.mkdir(parents=True, exist_ok=True)
KEY = (ROOT / "api.key").read_text().strip()
USER = (ROOT / "nextcloud.user").read_text().strip()
PASSWORD = (ROOT / "nextcloud.password").read_text().strip()
BASE = "https://cloud.nexus-strategie.fr/remote.php/dav/files/" + quote(USER, safe="") + "/"
LIMIT = 100 * 1024**3
RESERVE = 20 * 1024**3
app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
lock = threading.Lock()
jobs = {}
worker_lock = threading.Lock()
MODES = {"x2": ("realesrgan-x2plus",2,2,"realesrgan-x2-native.exe"),
         "x4": ("realesrgan-x4plus",4,4,"realesrgan-ncnn-vulkan.exe")}

def available(mode):
    model, _, _, exe = MODES[mode]
    return (AI/exe).is_file() and all((AI/"models"/(model+"."+e)).is_file() for e in ("bin","param"))

def auth(authorization: str = Header(default="")):
    if not secrets.compare_digest(authorization, "Bearer " + KEY):
        raise HTTPException(401)

def space():
    used = sum(p.stat().st_size for p in STORE.rglob("*") if p.is_file())
    if used >= LIMIT or shutil.disk_usage(STORE).free < RESERVE:
        raise RuntimeError("Storage limit reached")

@app.get("/health")
def health(): return {"status":"online"}

@app.get("/api/models", dependencies=[Depends(auth)])
def models():
    return {"models":[{"id":k,"name":k,"scale":v[2]} for k,v in MODES.items() if available(k)]}

class Request(BaseModel):
    path: str
    mode: str

def run(job, args, folder, progress=None):
    with (folder/"process.log").open("ab") as log:
        p = subprocess.Popen(args, cwd=AI, stdout=log, stderr=log)
        try:
            while p.poll() is None:
                if job["cancel"]: raise RuntimeError("Cancelled")
                space()
                if progress: progress()
                time.sleep(1)
            if p.returncode: raise RuntimeError("Processing failed")
        finally:
            if p.poll() is None:
                p.kill()
                p.wait()

def serial_work(job, path, mode):
    with worker_lock:
        if job["cancel"]:
            job.update(state="cancelled")
            return
        try:
            work(job, path, mode)
        except Exception:
            job.update(state="failed")

def work(job, path, mode):
    folder = STORE/job["id"]
    folder.mkdir()
    src = folder/"source"
    inp = folder/"input"; inp.mkdir()
    out = folder/"output"; out.mkdir()
    try:
        job.update(state="download",progress=0)
        with httpx.stream("GET", BASE+quote(path,safe="/"), auth=(USER,PASSWORD),timeout=60,follow_redirects=False) as r:
            r.raise_for_status()
            with src.open("wb") as f:
                for chunk in r.iter_bytes(1024*1024):
                    if job["cancel"]: raise RuntimeError("Cancelled")
                    f.write(chunk); space()
        info=json.loads(subprocess.check_output(["/usr/bin/ffprobe","-v","error","-select_streams","v:0","-show_streams","-of","json",str(src)]))["streams"][0]
        fps=str(Fraction(info["avg_frame_rate"]))
        if Fraction(fps)<=0 or Fraction(fps)>120: raise RuntimeError("Unsupported frame rate")
        w,h=info["width"],info["height"]
        if w*h>1920*1080: raise RuntimeError("Source exceeds prototype resolution limit")
        job.update(state="extract",progress=5)
        run(job,["/usr/bin/ffmpeg","-nostdin","-v","error","-i",str(src),"-vf","fps="+fps+(",pad=ceil(iw/2)*2:ceil(ih/2)*2" if mode=="x2" else ""),str(inp/"%06d.png")],folder)
        count=len(list(inp.glob("*.png")))
        if not count: raise RuntimeError("No frames")
        model,scale,target,exe=MODES[mode]
        job.update(state="enhance",progress=10)
        started=time.monotonic()
        def progress():
            completed=len(list(out.glob("*.png")))
            job["progress"]=min(89,10+int(80*completed/count))
            job["eta_seconds"]=int((time.monotonic()-started)*(count-completed)/completed) if completed else None
        run(job,[str(AI/exe),"-i",subprocess.check_output(["wslpath","-w",str(inp)],text=True).strip(),"-o",subprocess.check_output(["wslpath","-w",str(out)],text=True).strip(),"-n",model,"-s",str(scale),"-g","0","-t","512","-j","2:2:2","-f","png"],folder,progress)
        if len(list(out.glob("*.png")))!=count: raise RuntimeError("Missing frames")
        job.update(state="encode",progress=90,eta_seconds=None)
        run(job,["/usr/bin/ffmpeg","-nostdin","-v","error","-framerate",fps,"-i",str(out/"%06d.png"),"-i",str(src),"-map","0:v:0","-map","1:a:0?","-vf",f"crop={w*target}:{h*target}:0:0","-c:v","libx264","-preset","fast","-crf","18","-pix_fmt","yuv420p","-c:a","aac","-shortest","-movflags","+faststart",str(folder/"enhanced.mp4")],folder)
        if job["cancel"]: raise RuntimeError("Cancelled")
        job.update(state="done",progress=100)
    except Exception:
        job.update(state="cancelled" if job["cancel"] else "failed")
        (folder/"enhanced.mp4").unlink(missing_ok=True)
    finally:
        src.unlink(missing_ok=True)
        shutil.rmtree(inp,ignore_errors=True); shutil.rmtree(out,ignore_errors=True)

@app.post("/api/jobs",dependencies=[Depends(auth)])
def start(req: Request):
    path=req.path.strip("/")
    if not path or any(x in ("",".","..") for x in path.split("/")) or "\\" in path or req.mode not in MODES:
        raise HTTPException(400)
    if not available(req.mode): raise HTTPException(503, "Model unavailable")
    with lock:
        for j in jobs.values():
            if j["state"] not in ("done","failed","cancelled"):
                j["cancel"]=True
        job={"id":uuid.uuid4().hex,"state":"queued","progress":0,"cancel":False}
        jobs[job["id"]]=job
        threading.Thread(target=serial_work,args=(job,path,req.mode),daemon=True).start()
        return dict(job)

@app.get("/api/jobs/{id}",dependencies=[Depends(auth)])
def status(id:str):
    if id not in jobs: raise HTTPException(404)
    return dict(jobs[id])

@app.post("/api/jobs/{id}/cancel",dependencies=[Depends(auth)])
def cancel(id:str):
    if id not in jobs: raise HTTPException(404)
    jobs[id]["cancel"]=True
    return {"ok":True}

@app.get("/api/jobs/{id}/video",dependencies=[Depends(auth)])
def video(id:str):
    if id not in jobs or jobs[id]["state"]!="done": raise HTTPException(404)
    return FileResponse(STORE/id/"enhanced.mp4",media_type="video/mp4")

@app.post("/api/jobs/{id}/discard",dependencies=[Depends(auth)])
def discard(id:str):
    with lock:
        job=jobs.get(id)
        if job is None: raise HTTPException(404)
        if job["state"] not in ("done","failed","cancelled"): raise HTTPException(409)
        shutil.rmtree(STORE/id,ignore_errors=False)
        del jobs[id]
    return {"ok":True}

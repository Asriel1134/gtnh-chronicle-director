"""Numerical shot refinement with a local, indicative 2D control polygon (never a game view)."""
from __future__ import annotations
import argparse
import copy
import json
import math
from pathlib import Path
import sys

from director import DirectorError, load_json, validate_spec, DEFAULT_RENDER, json_bytes
from shots import look_at

def finite(v, bounds, name):
    n = float(v)
    if not math.isfinite(n) or not bounds[0] <= n <= bounds[1]:
        raise DirectorError(f"{name} 超出范围")
    return n

def validated(spec):
    spec = dict(spec)
    spec.pop('id', None)  # Never submit a modified shot under an existing job identifier.
    spec=validate_spec(spec)
    spec.pop('id',None)
    if 'keyframes' not in spec: raise DirectorError("镜头编辑器仅处理显式位置关键帧，不会修改原录像的预设")
    return spec

def refine(spec, *, rise=0, shift=(0,0,0), target=None, orbit=0, radius_scale=1, speed=1, aim=True):
    """Refine a fresh copy, retaining captured replay timestamps. Fixed target must come from real evidence."""
    spec=validated(spec)
    rise=finite(rise,(-2048,2048),"抬高"); orbit=finite(orbit,(-3600,3600),"环绕"); radius_scale=finite(radius_scale,(.05,20),"距离倍率")
    speed=finite(speed,(.05,20),"成片速度");shift=[finite(x,(-100000,100000),"平移") for x in shift]
    if len(shift)!=3 or target is not None and len(target)!=3:raise DirectorError("坐标必须为 XYZ")
    if target is not None: target=[finite(x,(-30000000,30000000),"目标") for x in target]
    if (radius_scale!=1 or orbit!=0) and target is None: raise DirectorError("绕行或改变距离前必须指定真实目标坐标")
    if not any([rise, orbit, radius_scale!=1, speed!=1, any(shift), aim and target is not None]):raise DirectorError("未指定任何调整")
    sn,cs=math.sin(math.radians(orbit)),math.cos(math.radians(orbit));prev=None
    for f in spec['keyframes']:
        x,y,z=f['position']
        if target is not None:
            px,pz=(x-target[0])*radius_scale,(z-target[2])*radius_scale
            x,z=target[0]+px*cs-pz*sn,target[2]+px*sn+pz*cs
        f['position']=[round(x+shift[0],6),round(y+rise+shift[1],6),round(z+shift[2],6)]
        if target is not None and aim:
            rot=look_at(f['position'], target, prev if prev is not None else f['rotation'][0])
            f['rotation']=[rot[0],rot[1],f['rotation'][2]];prev=rot[0]
        f['t']=round(f['t']/speed)
    return validated(spec)

def frame_stats(spec):
    f=validated(spec)['keyframes']; out=[]
    for a,b in zip(f,f[1:]):
        dt=(b['t']-a['t'])/1000.0
        out.append({'from_ms':a['t'],'to_ms':b['t'],'replay_speed':round((b['replayMs']-a['replayMs'])/1000/dt,5),
                    'chord_blocks_per_sec':round(math.dist(a['position'],b['position'])/dt,5)})
    return out

def project(points,axes,viewport):
    """Projection fit with fixed x/y scale and inverse transform. z-down on plan, y-up on elevation."""
    i,j=axes;w,h=viewport; xs=[p[i] for p in points]; ys=[p[j] for p in points]
    cx=(min(xs)+max(xs))/2;cy=(min(ys)+max(ys))/2
    scale=max(.000001,min((max(100,w)-56)/max(4,max(xs)-min(xs)),(max(100,h)-56)/max(4,max(ys)-min(ys))))
    sign=1 if j==2 else -1
    def f(x,y):return w/2+(x-cx)*scale,h/2+sign*(y-cy)*scale
    def inv(px,py):return (px-w/2)/scale+cx,(py-h/2)/(sign*scale)+cy
    return f,inv

def new_spec():
    return {'schema':1,'replay':'','label':'新镜头','render':dict(DEFAULT_RENDER),
        'keyframes':[{'t':0,'replayMs':0,'position':[0.,68.,0.],'rotation':[0.,0.,0.]},
                     {'t':3000,'replayMs':3000,'position':[0.,68.,3.],'rotation':[0.,0.,0.]}]}

def edit_camera(parent,spec,on_saved):
    import tkinter as tk
    from tkinter import ttk,messagebox,simpledialog
    window=tk.Toplevel(parent);window.title("精确机位 · Chronicle Director");window.geometry("940x680");window.minsize(680,500)
    model=copy.deepcopy(spec) if spec and 'keyframes' in spec else new_spec()
    model.pop('id',None); frames=model['keyframes']
    selected=[0]; drag=[None]; panels=[]; form={}; replay=tk.StringVar(value=model.get('replay',''))
    audio=tk.BooleanVar(value=isinstance(model.get('render'),dict) and model['render'].get('audio')=='game')
    curve=tk.StringVar(value=model.get('interpolation','linear')); note=tk.StringVar(value="点选或拖动机位。图中是投影控制点，不包含游戏地形、遮挡或真实光照。")
    wrap=ttk.Frame(window,padding=14);wrap.pack(fill='both',expand=True);wrap.columnconfigure(0,weight=3);wrap.columnconfigure(1,weight=1);wrap.rowconfigure(1,weight=1)
    head=ttk.Frame(wrap);head.grid(row=0,column=0,columnspan=2,sticky='ew',pady=(0,8));head.columnconfigure(1,weight=1)
    ttk.Label(head,text="录像文件").grid(row=0,column=0,sticky='w');ttk.Entry(head,textvariable=replay).grid(row=0,column=1,sticky='ew',padx=8)
    ttk.Label(head,text="摄像机插值").grid(row=0,column=2);ttk.Combobox(head,textvariable=curve,values=['linear','cubic-spline','catmull-rom-spline'],width=19,state='readonly').grid(row=0,column=3)
    views=ttk.Frame(wrap);views.grid(row=1,column=0,sticky='nsew',padx=(0,12));views.columnconfigure(0,weight=1)
    for idx,(title,axes) in enumerate([('俯视  X / Z',(0,2)),('侧视  X / Y',(0,1))]):
        ttk.Label(views,text=title).grid(row=idx*2,column=0,sticky='w');canvas=tk.Canvas(views,height=130,width=380,bg='#ffffff',highlightbackground='#c9cecd',highlightthickness=1)
        canvas.grid(row=idx*2+1,column=0,sticky='nsew',pady=(2,8));views.rowconfigure(idx*2+1,weight=1);panels.append([canvas,axes,None,[]])
    editor=ttk.Frame(wrap);editor.grid(row=1,column=1,sticky='nsew');editor.columnconfigure(1,weight=1)
    ttk.Label(editor,text="关键帧").grid(row=0,column=0,sticky='w'); choices=ttk.Combobox(editor,state='readonly',width=20);choices.grid(row=0,column=1,sticky='ew')
    names=['t','replayMs','X','Y','Z','yaw','pitch','roll']; labels=['成片毫秒','回放毫秒','X','Y','Z','朝向 yaw','俯仰 pitch','滚转 roll']
    for r,(n,label) in enumerate(zip(names,labels),1):
        form[n]=tk.StringVar();ttk.Label(editor,text=label).grid(row=r,column=0,sticky='w',pady=2);ttk.Entry(editor,textvariable=form[n],width=16).grid(row=r,column=1,sticky='ew',pady=2)
    def refresh_fields():
        i=selected[0];f=frames[i];choices.configure(values=[f"{j+1:02d} · {v['t']} ms" for j,v in enumerate(frames)]);choices.current(i)
        for n,v in zip(names,[f['t'],f['replayMs'],*f['position'],*f['rotation']]):form[n].set(v)
    def draw():
        pts=[f['position'] for f in frames]
        for panel in panels:
            canvas,axes,*_=panel;w,h=max(100,canvas.winfo_width()),max(100,canvas.winfo_height())
            forward,inv=project(pts,axes,(w,h));panel[2]=inv;pix=[forward(p[axes[0]],p[axes[1]]) for p in pts];panel[3]=pix
            canvas.delete('all')
            for col in range(14,w,28):
                for row in range(14,h,28):canvas.create_oval(col,row,col+1,row+1,fill='#c8d1d2',outline='')
            if len(pix)>1:canvas.create_line(*[c for v in pix for c in v],fill='#708788',width=2,dash=(4,2))
            for j,(x,y) in enumerate(pix):
                rad=6 if j==selected[0] else 4; color='#0c726b' if j==selected[0] else '#314747';canvas.create_oval(x-rad,y-rad,x+rad,y+rad,fill=color,outline='white')
                if len(pix)<40 or j==selected[0]:canvas.create_text(x+10,y-10,text=str(j+1),fill=color,anchor='w')
            f=frames[selected[0]];yaw,pitch=map(math.radians,f['rotation'][:2]);vec=(-math.sin(yaw)*math.cos(pitch),-math.sin(pitch),math.cos(yaw)*math.cos(pitch))
            x,y=pix[selected[0]];v1=vec[axes[0]];v2=vec[axes[1]]*(1 if axes[1]==2 else -1);canvas.create_line(x,y,x+26*v1,y+26*v2,arrow=tk.LAST,width=2,fill='#be771f')
    def pick(panel,e):
        dist=[(math.hypot(x-e.x,y-e.y),j) for j,(x,y) in enumerate(panel[3])]
        if not dist or min(dist)[0]>18:return
        selected[0]=min(dist)[1];drag[0]=(panel,panel[2]);refresh_fields();draw()
    def move(e):
        if not drag[0]:return
        panel,inv=drag[0];x,y=inv(e.x,e.y);a,b=panel[1];pos=frames[selected[0]]['position'];pos[a]=round(x,4);pos[b]=round(y,4);refresh_fields();draw()
    def choose(e=None):
        i=choices.current()
        if i>=0:selected[0]=i;refresh_fields();draw()
    choices.bind('<<ComboboxSelected>>',choose)
    for panel in panels:
        c=panel[0];c.bind('<Configure>',lambda e:draw());c.bind('<ButtonPress-1>',lambda e,p=panel:pick(p,e));c.bind('<B1-Motion>',move);c.bind('<ButtonRelease-1>',lambda e:drag.__setitem__(0,None))
    def read_frame():
        vals=[int(form[n].get().strip()) for n in names[:2]]+[finite(form[n].get(),(-30000000,30000000),n) for n in names[2:]]
        return {'t':vals[0],'replayMs':vals[1],'position':vals[2:5],'rotation':vals[5:8]}
    def apply():
        frames[selected[0]]=read_frame();refresh_fields();draw();note.set('已更新当前关键帧。保存时将核验完整镜头。')
    def add():
        apply();i=selected[0];a=frames[i];b=frames[i+1] if i+1<len(frames) else None
        if b:
            if b['t']-a['t']<2:raise ValueError('相邻帧间不足 2 ms')
            f={'t':(a['t']+b['t'])//2,'replayMs':(a['replayMs']+b['replayMs'])//2,'position':[(x+y)/2 for x,y in zip(a['position'],b['position'])],'rotation':[(x+y)/2 for x,y in zip(a['rotation'],b['rotation'])]}
        else:f=copy.deepcopy(a);f['t']+=1000;f['replayMs']+=1000
        frames.insert(i+1,f);selected[0]+=1;refresh_fields();draw()
    def remove():
        if len(frames)<=2: raise ValueError('至少保留两个关键帧')
        if selected[0]==0: raise ValueError('起点需固定在 0 ms；请调整其位置而非删除')
        frames.pop(selected[0]);selected[0]=min(selected[0],len(frames)-1);refresh_fields();draw()
    def aim():
        val=simpledialog.askstring('对准真实目标','目标 XYZ（空格或逗号分隔）',parent=window)
        if val is None:return
        trg=[float(x) for x in val.replace(',',' ').split()]
        if len(trg)!=3 or any(not math.isfinite(x) for x in trg):raise ValueError('需要 3 个有限坐标')
        f=read_frame();r=look_at(f['position'],trg,f['rotation'][0]);form['yaw'].set(r[0]);form['pitch'].set(r[1]);apply()
    def save():
        apply();model['replay']=replay.get().strip();model['interpolation']=curve.get()
        settings=model.setdefault('render',dict(DEFAULT_RENDER))
        if not isinstance(settings,dict):raise DirectorError('render 必须为 JSON 对象')
        if audio.get():settings['audio']='game'
        else:settings.pop('audio',None)
        result=validated(model)
        on_saved(result);window.destroy()
    def action(fn):
        def go():
            try:fn()
            except (ValueError,KeyError,IndexError,TypeError) as e:messagebox.showerror('未应用此更改',str(e),parent=window)
        return go
    for r,(txt,fn) in enumerate([('应用数值',apply),('朝向目标…',aim),('在后面插入关键帧',add),('删除所选帧',remove)],10):ttk.Button(editor,text=txt,command=action(fn)).grid(row=r,column=0,columnspan=2,sticky='ew',pady=2)
    ttk.Checkbutton(editor,text='导出游戏音效（MP4 + WAV）',variable=audio).grid(row=14,column=0,columnspan=2,sticky='w',pady=(6,0))
    foot=ttk.Frame(wrap);foot.grid(row=2,column=0,columnspan=2,sticky='ew',pady=(8,0));ttk.Label(foot,textvariable=note,wraplength=570).pack(side='left',fill='x',expand=True)
    ttk.Button(foot,text='返回任务草稿',command=action(save)).pack(side='right');ttk.Button(foot,text='放弃',command=window.destroy).pack(side='right',padx=6)
    refresh_fields();draw();return window

def main(argv=None):
    p=argparse.ArgumentParser(description="根据真实预览的人工/逐帧审查结果，数值修订相机，不修改源文件")
    p.add_argument('input');p.add_argument('output');p.add_argument('--label',help='输入是播放清单时要调整的唯一镜头名')
    p.add_argument('--rise',type=float,default=0);p.add_argument('--shift',type=float,nargs=3,default=(0,0,0));p.add_argument('--target',type=float,nargs=3)
    p.add_argument('--orbit',type=float,default=0);p.add_argument('--radius-scale',type=float,default=1);p.add_argument('--speed',type=float,default=1)
    p.add_argument('--keep-rotation',action='store_true',help='不重新对准目标');a=p.parse_args(argv)
    source=load_json(Path(a.input));is_list=isinstance(source,dict) and 'shots' in source
    if is_list:
        if set(source)!={'shots'} or not isinstance(source['shots'],list) or len(source['shots'])>200:raise DirectorError('无效镜头清单')
        matches=[i for i,s in enumerate(source['shots']) if isinstance(s,dict) and s.get('label')==a.label]
        if not a.label or len(matches)!=1:raise DirectorError('请用 --label 唯一指定要修改的镜头')
        spec=source['shots'][matches[0]]
    else:spec=source
    changed=refine(spec,rise=a.rise,shift=a.shift,target=a.target,orbit=a.orbit,radius_scale=a.radius_scale,speed=a.speed,aim=not a.keep_rotation)
    if is_list:source['shots'][matches[0]]=changed
    else:source=changed
    with Path(a.output).open('xb') as out:out.write(json_bytes(source))
    print(json.dumps({'saved':a.output,'intervals':frame_stats(changed),'verified_image':False},ensure_ascii=False))
    return 0
if __name__=='__main__':
    try:sys.exit(main())
    except (OSError,ValueError,TypeError,KeyError) as e:sys.exit('未保存：'+str(e))

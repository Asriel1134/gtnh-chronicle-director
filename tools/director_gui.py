"""Native, offline queue authoring and monitoring. Uses the same validated API as CLI."""
from pathlib import Path
import json
import os
import tkinter as tk
from tkinter import ttk, filedialog, messagebox
import threading
import subprocess
import time

from director import Queue, DirectorError, ACTIVE, TERMINAL, DEFAULT_RENDER, FPS, load_json, check_keys, decode, json_bytes, MAX_JSON

LABELS = {"queued": "等待", "preparing": "准备", "rendering": "渲染中", "succeeded": "完成",
          "failed": "失败", "cancelled": "已取消", "interrupted": "已中断", "unreadable": "状态异常"}


class Console(ttk.Frame):
    def __init__(self, parent, initial):
        super().__init__(parent, padding=18)
        self.parent = parent
        self.pack(fill="both", expand=True)
        self.queue = None
        self.busy = False
        self.paths = tk.StringVar(value=str(initial))
        self.replay = tk.StringVar()
        self.preset = tk.StringVar()
        self.label = tk.StringVar()
        self.game_audio = tk.BooleanVar(value=False)
        self.jsonpath = tk.StringVar()
        self.settings = {k: tk.StringVar(value=str(v)) for k, v in DEFAULT_RENDER.items()}
        self.armed_text = tk.StringVar(value="未连接")
        self.client_text=tk.StringVar(value="游戏未确认")
        self.note = tk.StringVar(value="先选择游戏实例，再提交镜头；只有显式启用队列才开始渲染。")
        self.details = tk.StringVar(value="")
        self.columnconfigure(0, weight=1)
        self.rowconfigure(3, weight=1)
        self.build()
        self.connect(silent=True)
        self.after(1500, self.poll)

    def build(self):
        header = ttk.Frame(self)
        header.grid(row=0, column=0, sticky="ew", pady=(0, 12))
        header.columnconfigure(1, weight=1)
        ttk.Label(header, text="Chronicle  导演台", font=("Segoe UI", 19, "bold")).grid(row=0, column=0, columnspan=3, sticky="w")
        ttk.Label(header, text="游戏实例").grid(row=1, column=0, padx=(0, 8), pady=(12, 0))
        ttk.Entry(header, textvariable=self.paths).grid(row=1, column=1, sticky="ew", pady=(12, 0))
        ttk.Button(header, text="浏览…", command=self.browse).grid(row=1, column=2, padx=6, pady=(12, 0))
        ttk.Button(header, text="连接", command=self.connect).grid(row=1, column=3, pady=(12, 0))
        controls = ttk.Frame(self)
        controls.grid(row=1, column=0, sticky="ew", pady=(0, 12))
        ttk.Label(controls, textvariable=self.armed_text, font=("Segoe UI", 10, "bold")).pack(side="left", padx=(0, 12))
        ttk.Button(controls, text="启用队列", command=self.arm).pack(side="left", padx=3)
        ttk.Button(controls, text="暂停队列", command=self.pause).pack(side="left", padx=3)
        ttk.Label(controls,textvariable=self.client_text).pack(side="left",padx=8)
        ttk.Button(controls, text="检查环境", command=self.diagnose).pack(side="right")
        self.nb = ttk.Notebook(self)
        self.nb.grid(row=2, column=0, sticky="ew", pady=(0, 12))
        preset_panel = ttk.Frame(self.nb, padding=12)
        json_panel = ttk.Frame(self.nb, padding=12)
        self.nb.add(preset_panel, text="录像预设")
        self.nb.add(json_panel, text="精确镜头 / 批处理 JSON")
        preset_panel.columnconfigure(1, weight=1)
        ttk.Label(preset_panel, text="录像").grid(row=0, column=0, sticky="w", padx=(0, 8))
        self.replay_list = ttk.Combobox(preset_panel, textvariable=self.replay, state="readonly")
        self.replay_list.grid(row=0, column=1, sticky="ew")
        self.replay_list.bind("<<ComboboxSelected>>", lambda e: self.refresh_presets())
        ttk.Button(preset_panel, text="刷新", command=self.refresh_replays).grid(row=0, column=2, padx=(6,0))
        ttk.Label(preset_panel, text="镜头预设").grid(row=1, column=0, sticky="w", pady=6)
        self.preset_list = ttk.Combobox(preset_panel, textvariable=self.preset, state="readonly")
        self.preset_list.grid(row=1, column=1, sticky="ew", pady=6)
        ttk.Label(preset_panel, text="任务名称").grid(row=2, column=0, sticky="w")
        ttk.Entry(preset_panel, textvariable=self.label).grid(row=2, column=1, sticky="ew")
        resolution = ttk.Frame(preset_panel)
        resolution.grid(row=3, column=0, columnspan=3, sticky="ew", pady=(10, 6))
        for col, (field, lbl) in enumerate([("width", "宽"), ("height", "高"), ("fps", "FPS"), ("mbps", "Mbps")]):
            ttk.Label(resolution, text=lbl).grid(row=0, column=col*2, padx=(0,4))
            if field == "fps":
                control = ttk.Combobox(resolution, textvariable=self.settings[field], width=5, values=FPS, state="readonly")
            else:
                control = ttk.Entry(resolution, textvariable=self.settings[field], width=8)
            control.grid(row=0, column=col*2+1, padx=(0,16))
        ttk.Checkbutton(resolution, text="导出游戏音效（MP4 + WAV）", variable=self.game_audio).grid(row=0, column=8, sticky="w")
        actions = ttk.Frame(preset_panel)
        actions.grid(row=4, column=0, columnspan=3, sticky="e")
        ttk.Button(actions, text="生成低清预览", command=lambda:self.submit_preset(True)).pack(side="left", padx=4)
        ttk.Button(actions, text="提交正式渲染", command=lambda:self.submit_preset(False)).pack(side="left")
        json_panel.columnconfigure(0, weight=1)
        ttk.Label(json_panel, text="导入或编辑镜头 JSON。每个镜头独立设置音轨：render.audio = \"game\" 或 \"off\"。").grid(row=0,column=0,columnspan=2,sticky="w",pady=(0,8))
        ttk.Entry(json_panel, textvariable=self.jsonpath, state="readonly").grid(row=1,column=0,sticky="ew")
        ttk.Button(json_panel,text="打开 JSON…",command=self.open_json).grid(row=1,column=1,padx=8)
        self.editor=tk.Text(json_panel,height=6,wrap="none",font=("Consolas",10),undo=True)
        self.editor.grid(row=2,column=0,columnspan=2,sticky="ew",pady=(6,0))
        scroll=ttk.Scrollbar(json_panel,orient="horizontal",command=self.editor.xview)
        scroll.grid(row=3,column=0,columnspan=2,sticky="ew")
        self.editor.configure(xscrollcommand=scroll.set)
        row = ttk.Frame(json_panel)
        row.grid(row=4,column=0,columnspan=2,sticky="ew",pady=(6,0))
        ttk.Button(row,text="新建",command=self.clear_json).pack(side="left")
        ttk.Button(row,text="另存 JSON…",command=self.save_json).pack(side="left",padx=4)
        ttk.Button(row,text="精确机位…",command=self.camera_editor).pack(side="left")
        ttk.Button(row,text="提交正式列表",command=lambda:self.submit_json(False)).pack(side="right")
        ttk.Button(row,text="提交预览列表",command=lambda:self.submit_json(True)).pack(side="right",padx=4)
        frame = ttk.Frame(self)
        frame.grid(row=3,column=0,sticky="nsew")
        frame.rowconfigure(0,weight=1)
        frame.columnconfigure(0,weight=1)
        self.table = ttk.Treeview(frame, columns=("label","state","time","message"), show="headings", height=8)
        for column, label, width in [("label","任务",190),("state","状态",100),("time","更新于",140),("message","详情",370)]:
            self.table.heading(column, text=label)
            self.table.column(column,width=width,minwidth=65,stretch=column in ("label","message"))
        self.table.grid(row=0,column=0,sticky="nsew")
        scrollbar=ttk.Scrollbar(frame,orient="vertical",command=self.table.yview)
        scrollbar.grid(row=0,column=1,sticky="ns")
        self.table.configure(yscrollcommand=scrollbar.set)
        self.table.bind("<<TreeviewSelect>>",self.show_selected)
        row=ttk.Frame(self)
        row.grid(row=4,column=0,sticky="ew",pady=(8,0))
        ttk.Button(row,text="查看输出",command=self.open_output).pack(side="left")
        self.wav_button=ttk.Button(row,text="打开音轨 WAV",command=lambda:self.open_output(audio=True),state="disabled")
        self.wav_button.pack(side="left",padx=4)
        ttk.Button(row,text="复制 ID",command=self.copy_id).pack(side="left",padx=4)
        ttk.Button(row,text="载入任务",command=self.load_selected).pack(side="left")
        ttk.Button(row,text="取消选中",command=self.cancel).pack(side="right")
        ttk.Button(row,text="重新提交",command=self.retry).pack(side="right",padx=4)
        ttk.Label(self,textvariable=self.details,wraplength=850).grid(row=5,column=0,sticky="w",pady=(10,2))
        ttk.Label(self,textvariable=self.note,wraplength=850,foreground="#666666").grid(row=6,column=0,sticky="ew")

    def error(self, exc):
        self.note.set(str(exc))
        messagebox.showerror("Chronicle Director", str(exc), parent=self.parent)

    def run(self, action, on_success=None):
        if self.busy:
            self.note.set("正在读取录像或提交，请稍候")
            return
        self.busy=True
        self.note.set("处理中…")
        def invoke():
            try:
                result=action()
            except Exception as e:
                self.results.append((False,e,on_success))
            else:
                self.results.append((True,result,on_success))
        self.results=[]
        threading.Thread(target=invoke,daemon=True).start()
        self.after(100,self.check_result)

    def check_result(self):
        if not self.results:
            self.after(100,self.check_result)
            return
        ok, result, callback=self.results.pop()
        self.busy=False
        if not ok:
            self.error(result)
        else:
            self.note.set("已完成")
            if callback:
                callback(result)
        self.refresh_queue()

    def connect(self, silent=False):
        if self.busy:
            return
        try:
            queue=Queue(self.paths.get())
        except (OSError, DirectorError) as e:
            if not silent:
                self.error(e)
            return
        self.queue=queue
        self.paths.set(str(queue.instance))
        self.refresh_replays()
        self.refresh_queue()
        self.note.set("已连接本地任务目录。游戏必须位于主菜单；请勿在联机时开始批量任务。")

    def require_queue(self):
        if self.queue is None:
            self.error(DirectorError("请先选择游戏实例并连接"))
            return None
        return self.queue

    def browse(self):
        if self.busy:
            return
        path=filedialog.askdirectory(initialdir=self.paths.get() or ".")
        if path:
            self.paths.set(path)
            self.connect()

    def refresh_replays(self):
        q=self.require_queue()
        if not q:
            return
        try:
            names=q.replays()
            self.replay_list["values"]=names
            if self.replay.get() not in names:
                self.replay.set(names[0] if names else "")
            self.refresh_presets()
        except (DirectorError,OSError) as e:
            self.error(e)

    def refresh_presets(self):
        q=self.queue
        name=self.replay.get()
        if not q or not name:
            self.preset_list["values"]=[]
            self.preset.set("")
            return
        def update(names):
            if name != self.replay.get():
                return
            self.preset_list["values"]=names
            self.preset.set(names[0] if names else "")
        self.run(lambda:q.presets(name),update)

    def refresh_queue(self):
        if not self.queue:
            return
        try:
            active=self.queue.armed()
            self.armed_text.set("队列已启用" if active else "队列已暂停")
            client=self.queue.heartbeat()
            state=client["state"]
            descriptions={"not_seen":"未收到游戏心跳","unreadable":"心跳无效","unavailable":"游戏/ReplayMod 不兼容","paused":"游戏等待启用","waiting_menu":"等待游戏返回主菜单","idle":"游戏就绪","ready":"游戏就绪","opening":"正在载入回放世界","rendering":"游戏正在处理任务"}
            client_desc=descriptions.get(state,state)
            if client["stale"] and state not in ("not_seen","unreadable"):
                client_desc+="（心跳过期，不代表停止）"
            self.client_text.set(client_desc)
            rows=self.queue.listing()
            selected=self.table.selection()
            children=set(self.table.get_children())
            for row in rows:
                identifier=row["id"]
                values=(row.get("label",identifier[:8]), LABELS.get(row["state"],row["state"]),
                    time.strftime("%H:%M:%S",time.localtime(row.get("updatedMs",0)/1000)),
                    str(row.get("message","")))
                if identifier in children:
                    self.table.item(identifier, values=values)
                    children.remove(identifier)
                else:
                    self.table.insert("","end",iid=identifier,values=values)
            for identifier in children:
                self.table.delete(identifier)
            for index,row in enumerate(rows):
                self.table.move(row["id"],"",index)
            for identifier in selected:
                if self.table.exists(identifier):
                    self.table.selection_add(identifier)
            self.show_selected()
        except (DirectorError,OSError) as e:
            self.note.set(f"读取队列失败：{e}")

    def poll(self):
        if not self.busy:
            self.refresh_queue()
        self.after(1500,self.poll)

    def arm(self):
        q=self.require_queue()
        if q and messagebox.askyesno("启用队列","游戏在主菜单时将自动处理已提交及新提交的任务。请确认未在游玩或使用其他录像。",parent=self.parent):
            self.run(q.arm)

    def pause(self):
        q=self.require_queue()
        if q:
            self.run(q.pause)

    def submit_preset(self, preview):
        q=self.require_queue()
        if not q:
            return
        try:
            spec={"replay":self.replay.get(),"preset":self.preset.get(),"render":{k:int(v.get()) for k,v in self.settings.items()}}
            if self.game_audio.get():
                spec["render"]["audio"]="game"
            if self.label.get().strip():
                spec["label"]=self.label.get()
        except ValueError:
            self.error("渲染参数必须为整数")
            return
        self.run(lambda:q.submit([spec],preview),self.submitted)

    def receive_camera_spec(self,spec):
        text=json_bytes(spec).decode("utf-8")
        self.jsonpath.set("")
        self.editor.delete("1.0","end")
        self.editor.insert("1.0",text)
        self.nb.select(1)
        self.note.set("精确机位已更新。请先保存方案，再提交预览或正式渲染。")

    def clear_json(self):
        if self.editor.get("1.0","end-1c").strip() and not messagebox.askyesno("新建任务","清空未提交的编辑内容？",parent=self.parent):
            return
        self.editor.delete("1.0","end")
        self.jsonpath.set("")

    def camera_editor(self):
        text=self.editor.get("1.0","end-1c").strip()
        spec=None
        try:
            if text:
                spec=decode(text.encode("utf-8"))
                if not isinstance(spec,dict) or "keyframes" not in spec:
                    raise DirectorError("当前内容为命名预设或播放列表，请先另存，再新建显式关键帧任务。")
                spec.pop("id",None)
            from camera_editor import edit_camera
            edit_camera(self.parent,spec,self.receive_camera_spec)
        except (DirectorError,ValueError,OSError,ImportError) as e:
            self.error(e)

    def load_selected(self):
        q=self.require_queue()
        selected=self.selected() if q else None
        if not selected:
            return
        if self.editor.get("1.0","end-1c").strip() and not messagebox.askyesno("载入任务","用所选任务替换 JSON 编辑框中的内容？",parent=self.parent):
            return
        def load():
            spec=q.request(selected)
            spec.pop("id",None)
            return spec
        self.run(load,self.receive_camera_spec)

    def open_json(self):
        path=filedialog.askopenfilename(filetypes=[("JSON","*.json")])
        if not path:
            return
        try:
            obj=load_json(Path(path))
            text=json_bytes(obj).decode("utf-8")
        except (DirectorError,OSError) as e:
            self.error(e);return
        self.jsonpath.set(path)
        self.editor.delete("1.0","end")
        self.editor.insert("1.0",text)

    def editor_text(self):
        text=self.editor.get("1.0","end-1c").encode("utf-8")
        if not text.strip() or len(text)>MAX_JSON:
            raise DirectorError("JSON 内容为空或过大")
        return text

    def save_json(self):
        try:
            content=json_bytes(decode(self.editor_text()))
            path=filedialog.asksaveasfilename(defaultextension=".json",filetypes=[("JSON","*.json")])
            if path:
                Path(path).write_bytes(content)
                self.jsonpath.set(path)
        except (DirectorError,OSError) as e:
            self.error(e)

    def submit_json(self,preview):
        q=self.require_queue()
        if not q:
            return
        try:
            content=self.editor_text()
        except DirectorError as e:
            self.error(e);return
        def submit():
            obj=decode(content)
            if isinstance(obj,dict) and "shots" in obj:
                check_keys(obj,{"shots"},{"shots"},"播放列表")
                if not isinstance(obj["shots"],list):
                    raise DirectorError("shots 必须为数组")
                return q.submit(obj["shots"],preview)
            return q.submit([obj],preview)
        self.run(submit,self.submitted)

    def submitted(self, ids):
        self.note.set(f"已提交 {len(ids)} 个任务；{'等待游戏处理' if self.queue.armed() else '队列已暂停，请按需启用'}")

    def selected(self):
        values=self.table.selection()
        if not values:
            self.error(DirectorError("请选择一个任务"))
            return None
        return values[0]

    def show_selected(self,event=None):
        selected=self.table.selection()
        self.wav_button.state(["disabled"])
        if not selected:
            self.details.set("")
            return
        if selected:
            try:
                status=self.queue.status(selected[0])
                note = str(status.get("message",""))
                if status.get("state")=="succeeded" and isinstance(status.get("audio"), dict) and status.get("audioOutput"):
                    self.wav_button.state(["!disabled"])
                    note += " · " + ("音轨已生成，本段音效为静默" if status["audio"].get("silent") else "游戏音效 · 独立 WAV 可用")
                self.details.set(selected[0]+"  •  "+note)
            except (DirectorError,OSError) as e:
                self.details.set(str(e))

    def copy_id(self):
        selected=self.selected()
        if selected:
            self.parent.clipboard_clear()
            self.parent.clipboard_append(selected)

    def cancel(self):
        q=self.require_queue()
        selected=self.selected() if q else None
        if selected:
            if messagebox.askyesno("请求取消","取消请求由游戏安全处理。若正在编码，可能需等待渲染步骤结束。",parent=self.parent):
                self.run(lambda:q.cancel(selected),lambda _:self.note.set("已请求取消，等待游戏确认"))

    def retry(self):
        q=self.require_queue()
        selected=self.selected() if q else None
        if selected:
            self.run(lambda:q.retry(selected),lambda i:self.submitted([i]))

    def open_output(self, audio=False):
        q=self.require_queue()
        selected=self.selected() if q else None
        if selected:
            try:
                outputs=q.outputs(selected)
                if audio and "wav" not in outputs:
                    raise DirectorError("此任务按无音轨模式渲染。要获得 WAV，请启用游戏音效后提交新任务。")
                path=Path(outputs["wav" if audio else "path"])
                if os.name=="nt":
                    os.startfile(str(path))
                else:
                    messagebox.showinfo("音轨文件" if audio else "视频文件", str(path),parent=self.parent)
            except (DirectorError,OSError) as e:
                self.error(e)

    def diagnose(self):
        q=self.require_queue()
        if q:
            self.run(q.diagnose,lambda d:messagebox.showinfo("本地环境检查",json.dumps(d,ensure_ascii=False,indent=2),parent=self.parent))


def launch(initial):
    root=tk.Tk()
    root.title("Chronicle Director · 导演台")
    root.geometry("960x770")
    root.minsize(790,680)
    root.option_add("*Font",("Segoe UI",10))
    Console(root,initial)
    root.mainloop()

#!/usr/bin/env python3
import argparse
import os
import tkinter as tk
import tkinter.font as tkfont
from tkinter import ttk, messagebox
import serial
import serial.tools.list_ports


def apply_hidpi_scaling(root: tk.Tk, scale: float):
    root.tk.call("tk", "scaling", 1.3333 * scale)

    base_size = max(10, int(round(11 * scale)))
    for font_name in (
        "TkDefaultFont",
        "TkTextFont",
        "TkFixedFont",
        "TkMenuFont",
        "TkHeadingFont",
        "TkCaptionFont",
    ):
        try:
            f = tkfont.nametofont(font_name)
            f.configure(size=base_size)
        except tk.TclError:
            pass

    style = ttk.Style(root)
    pad_x = int(round(6 * scale))
    pad_y = int(round(4 * scale))
    style.configure("TButton", padding=(pad_x, pad_y))
    style.configure("TEntry", padding=(pad_x // 2, pad_y // 2))
    style.configure("TCombobox", padding=(pad_x // 2, pad_y // 2))
    style.configure("TLabelframe", padding=int(round(8 * scale)))
    style.configure("Horizontal.TScale", sliderlength=int(round(24 * scale)))


class ZapGui:
    def __init__(self, root: tk.Tk, scale: float = 2.0):
        self.root = root
        self.scale = scale
        apply_hidpi_scaling(self.root, self.scale)

        self.root.title("ESP32-C6 Zap 频率控制器")
        self.root.resizable(True, True)

        self.ser: serial.Serial | None = None
        self.rx_buf = bytearray()

        self._build_ui()
        self.refresh_ports()
        self._auto_connect()
        self._poll_serial()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    def _build_ui(self):
        pad = int(round(10 * self.scale))
        small_pad = int(round(6 * self.scale))
        main = ttk.Frame(self.root, padding=pad)
        main.grid(sticky="nsew")
        self.root.columnconfigure(0, weight=1)
        self.root.rowconfigure(0, weight=1)
        main.columnconfigure(0, weight=1)

        # --- 串口连接区 ---
        conn_frame = ttk.LabelFrame(main, text="串口连接", padding=pad)
        conn_frame.grid(row=0, column=0, sticky="ew", pady=(0, pad))
        conn_frame.columnconfigure(1, weight=1)

        ttk.Label(conn_frame, text="端口:").grid(row=0, column=0, padx=(0, small_pad))
        self.port_var = tk.StringVar()
        self.port_combo = ttk.Combobox(
            conn_frame, textvariable=self.port_var, width=28, state="readonly"
        )
        self.port_combo.grid(row=0, column=1, sticky="ew", padx=(0, small_pad))

        ttk.Button(conn_frame, text="刷新", command=self.refresh_ports, width=6).grid(
            row=0, column=2, padx=(0, small_pad)
        )
        self.conn_btn = ttk.Button(
            conn_frame, text="连接", command=self.toggle_connect, width=8
        )
        self.conn_btn.grid(row=0, column=3)

        self.status_var = tk.StringVar(value="未连接")
        ttk.Label(conn_frame, textvariable=self.status_var, foreground="#666").grid(
            row=1, column=0, columnspan=4, sticky="w", pady=(small_pad, 0)
        )

        # --- 频率控制区 ---
        freq_frame = ttk.LabelFrame(main, text="频率控制 (固定 2ms 高电平脉冲)", padding=pad)
        freq_frame.grid(row=1, column=0, sticky="ew", pady=(0, pad))
        freq_frame.columnconfigure(0, weight=1)

        input_row = ttk.Frame(freq_frame)
        input_row.grid(row=0, column=0, sticky="ew", pady=(0, small_pad))

        ttk.Label(input_row, text="频率 (Hz):").pack(side="left")
        self.freq_var = tk.StringVar(value="100")
        self.freq_entry = ttk.Entry(input_row, textvariable=self.freq_var, width=10)
        self.freq_entry.pack(side="left", padx=small_pad)
        self.freq_entry.bind("<Return>", lambda _e: self.apply_entry_freq())

        ttk.Button(input_row, text="应用", command=self.apply_entry_freq, width=8).pack(
            side="left", padx=(0, small_pad)
        )
        ttk.Button(input_row, text="停止 (0 Hz)", command=self.stop_output, width=11).pack(
            side="left"
        )

        self.slider_var = tk.DoubleVar(value=100.0)
        self.slider = ttk.Scale(
            freq_frame,
            from_=1,
            to=400,
            orient="horizontal",
            variable=self.slider_var,
            command=self._on_slider_move,
        )
        self.slider.grid(row=1, column=0, sticky="ew", pady=(0, small_pad))
        self.slider.bind("<ButtonRelease-1>", lambda _e: self.apply_slider_freq())

        preset_row = ttk.Frame(freq_frame)
        preset_row.grid(row=2, column=0, sticky="ew", pady=(0, small_pad))
        for hz in (1, 5, 10, 25, 50, 100, 200, 400):
            ttk.Button(
                preset_row,
                text=f"{hz}Hz",
                width=6,
                command=lambda v=hz: self.set_freq(v),
            ).pack(side="left", padx=2)

        self.period_var = tk.StringVar(value="周期: 10.000 ms (高 2.000 ms / 低 8.000 ms)")
        ttk.Label(freq_frame, textvariable=self.period_var).grid(
            row=3, column=0, sticky="w"
        )

        # --- 通讯日志区 ---
        log_frame = ttk.LabelFrame(main, text="串口日志", padding=pad)
        log_frame.grid(row=2, column=0, sticky="nsew")
        main.rowconfigure(2, weight=1)
        log_frame.columnconfigure(0, weight=1)
        log_frame.rowconfigure(0, weight=1)

        self.log_text = tk.Text(log_frame, height=8, width=50, state="disabled")
        self.log_text.grid(row=0, column=0, sticky="nsew")

        ttk.Button(log_frame, text="清空日志", command=self.clear_log, width=10).grid(
            row=1, column=0, sticky="e", pady=(small_pad, 0)
        )

    def _append_log(self, msg: str):
        self.log_text.configure(state="normal")
        self.log_text.insert("end", msg + "\n")
        self.log_text.see("end")
        self.log_text.configure(state="disabled")

    def clear_log(self):
        self.log_text.configure(state="normal")
        self.log_text.delete("1.0", "end")
        self.log_text.configure(state="disabled")

    def refresh_ports(self):
        ports = list(serial.tools.list_ports.comports())
        items = []
        preferred_idx = 0
        for i, p in enumerate(ports):
            desc = p.description or ""
            items.append(f"{p.device} - {desc}")
            if any(k in desc for k in ("Pico", "ESP", "Espressif", "JTAG")) or "ttyACM" in p.device or "ttyUSB" in p.device:
                preferred_idx = i
        self.port_combo["values"] = items
        if items:
            self.port_combo.current(preferred_idx)
        else:
            self.port_var.set("")

    def toggle_connect(self):
        if self.ser is not None:
            self._disconnect()
        else:
            self._connect()

    def _auto_connect(self):
        sel = self.port_var.get()
        if sel and (
            any(k in sel for k in ("Pico", "ESP", "Espressif", "JTAG", "ttyACM", "ttyUSB"))
        ):
            self._connect()

    def _connect(self):
        sel = self.port_var.get()
        if not sel:
            messagebox.showwarning("提示", "未检测到可用串口，请先连接 Pico 并点击刷新。")
            return
        dev = sel.split(" - ", 1)[0]
        try:
            self.ser = serial.Serial(dev, baudrate=115200, timeout=0)
            self.rx_buf.clear()
            self.conn_btn.configure(text="断开")
            self.status_var.set(f"已连接: {dev}")
            self._append_log(f"[系统] 已连接到 {dev}")
            self._send_line("STATUS")
        except serial.SerialException as e:
            self.ser = None
            messagebox.showerror("连接失败", str(e))

    def _disconnect(self):
        if self.ser is not None:
            try:
                self.ser.close()
            except serial.SerialException:
                pass
            self.ser = None
        self.conn_btn.configure(text="连接")
        self.status_var.set("未连接")
        self._append_log("[系统] 已断开连接")

    def _update_period_label(self, freq: float):
        if freq <= 0:
            self.period_var.set("输出已停止 (GPIO14 = 低电平)")
            return
        period_ms = 1000.0 / freq
        low_ms = max(0.0, period_ms - 2.0)
        self.period_var.set(
            f"周期: {period_ms:.3f} ms (高 2.000 ms / 低 {low_ms:.3f} ms)"
        )

    def _on_slider_move(self, val_str: str):
        val = int(round(float(val_str)))
        self.freq_var.set(str(val))
        self._update_period_label(float(val))

    def apply_slider_freq(self):
        val = int(round(self.slider_var.get()))
        self.set_freq(val)

    def apply_entry_freq(self):
        try:
            freq = float(self.freq_var.get().strip())
        except ValueError:
            messagebox.showerror("输入错误", "请输入有效的数字频率 (例如 100 或 0.5)。")
            return
        if freq < 0 or freq > 400:
            messagebox.showerror("范围错误", "频率范围应在 0 ~ 400 Hz 之间 (高电平固定 2ms)。")
            return
        self.set_freq(freq)

    def stop_output(self):
        self.set_freq(0)

    def set_freq(self, freq: float):
        if freq == int(freq):
            freq_text = str(int(freq))
        else:
            freq_text = f"{freq:g}"
        self.freq_var.set(freq_text)
        if 1 <= freq <= 400:
            self.slider_var.set(freq)
        self._update_period_label(freq)
        self._send_line(freq_text)

    def _send_line(self, line: str):
        if self.ser is None:
            self.refresh_ports()
            self._auto_connect()
        if self.ser is None:
            self._append_log(f"[未连接] 未发送: {line}")
            return
        try:
            self.ser.write((line + "\n").encode("ascii"))
            self.ser.flush()
            self._append_log(f"> {line}")
        except serial.SerialException as e:
            self._append_log(f"[错误] 发送失败: {e}")
            self._disconnect()

    def _poll_serial(self):
        if self.ser is not None:
            try:
                waiting = self.ser.in_waiting
                if waiting > 0:
                    data = self.ser.read(waiting)
                    self.rx_buf.extend(data)
                    while b"\n" in self.rx_buf:
                        idx = self.rx_buf.index(b"\n")
                        raw_line = bytes(self.rx_buf[:idx]).decode("utf-8", errors="replace").strip()
                        del self.rx_buf[: idx + 1]
                        if raw_line:
                            self._append_log(f"< {raw_line}")
            except (serial.SerialException, OSError) as e:
                self._append_log(f"[错误] 串口断开: {e}")
                self._disconnect()
        self.root.after(50, self._poll_serial)

    def _on_close(self):
        self._disconnect()
        self.root.destroy()


def main():
    parser = argparse.ArgumentParser(description="Pico Zap 频率控制器 GUI")
    parser.add_argument(
        "--scale",
        type=float,
        default=float(os.environ.get("ZAP_SCALE", "2.0")),
        help="HiDPI 缩放倍数 (默认 2.0，可通过 ZAP_SCALE 环境变量或 --scale 调整)",
    )
    args = parser.parse_args()

    root = tk.Tk()
    ZapGui(root, scale=args.scale)
    root.mainloop()


if __name__ == "__main__":
    main()

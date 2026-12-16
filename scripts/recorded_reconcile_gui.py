# SPDX-License-Identifier: Apache-2.0
"""Select fresh inputs for an existing local reconciliation profile."""
import os
from pathlib import Path
import subprocess
import sys

from recorded_csv_reconcile import read_profile_snapshot


def select_run(root, dialogs, messages):
    """Use filename-only dialogs; cancel at any step without creating files."""
    def choose(title, suffix):
        return dialogs.askopenfilename(parent=root, title=title,
                                       filetypes=[(suffix.upper(), "*." + suffix)])

    profile_path = choose("저장된 업무 프로필 선택", "json")
    if not profile_path:
        return None
    profile, profile_digest = read_profile_snapshot(Path(profile_path))
    left_format, right_format = profile["formats"]
    left_id, right_id = profile["file_ids"]
    candidate = choose("프로필에 대응하는 스킬 후보 선택", "json")
    if not candidate:
        return None
    if left_format == "tax_xml":
        folder = messages.askyesnocancel("XML 원본", "여러 XML이 있는 폴더를 선택할까요?\n예: 폴더 / 아니오: XML 한 개", parent=root)
        if folder is None:
            return None
        left = (dialogs.askdirectory(parent=root, title="XML 원본 폴더 선택", mustexist=True)
                if folder else choose("XML 원본 선택", "xml"))
    else:
        left = choose("비교 기준 원본 선택", left_format)
    if not left:
        return None
    right = choose("비교 대상 자료 선택", right_format)
    if not right:
        return None
    template = choose("동일 PDF 템플릿 선택", "json") if left_format == "pdf" else None
    if left_format == "pdf" and not template:
        return None
    output = dialogs.asksaveasfilename(parent=root, title="새 결과 JSON 저장 위치", defaultextension=".json",
                                       filetypes=[("JSON", "*.json")], confirmoverwrite=False)
    if not output:
        return None
    if os.path.lexists(output):
        raise ValueError("결과는 기존 파일이 아닌 새 경로를 선택하세요.")
    options = profile["options"]
    mapping = "\n".join(options["key"] + options["amount"])
    detail = (f"프로필: {profile_path}\n스킬 후보: {candidate}\n기준: {left}\n대상: {right}\n"
              f"결과: {output}\n" + (f"PDF 템플릿: {template}\n" if template else "") +
              f"형식: {left_format} → {right_format}\n"
              f"시트: {options['expected_sheet'] or '-'} → {options['actual_sheet'] or '-'}\n"
              f"인코딩: {options['expected_encoding']} → {options['actual_encoding']}\n"
              f"\n열 매핑:\n{mapping}\n금액 소수 자릿수: {options['scale']}\n\n"
              "선택 자료를 읽고 새 로컬 결과만 생성합니다. ERP 입력·외부 전송 없음.")
    if not messages.askokcancel("선택한 업무 실행", detail, parent=root):
        return None
    # Fixed local executable and argument vector, no shell or Codex invocation.
    engine = Path(__file__).with_name("recorded_csv_reconcile.py").resolve()
    args = [sys.executable, str(engine), "--reconcile-candidate", candidate,
            "--use-profile", profile_path, "--profile-sha256", profile_digest,
            "--expected", left_id + "=" + left,
            "--actual", right_id + "=" + right, "--result-output", output]
    if template:
        args += ["--expected-pdf-template", template]
    return args, output


def main():
    try:
        import tkinter as tk
        from tkinter import filedialog, messagebox, ttk
    except (ImportError, RuntimeError) as error:
        print("GUI unavailable; use the existing reconciliation CLI (" + type(error).__name__ + ").")
        return 2
    try:
        root = tk.Tk()
    except tk.TclError:
        print("GUI display unavailable; use the existing reconciliation CLI.")
        return 2
    root.withdraw()
    try:
        selection = select_run(root, filedialog, messagebox)
        if selection is None:
            root.destroy()
            return 0
        args, output = selection
        process = subprocess.Popen(args, shell=False)
    except (OSError, ValueError, TypeError, KeyError):
        messagebox.showerror("실행할 수 없음", "프로필, 입력 선택 및 실행 환경을 확인하세요. 기존 CLI에서 상세 오류를 확인할 수 있습니다.", parent=root)
        root.destroy()
        return 2
    root.title("EDITH 업무 대조")
    ttk.Label(root, text="선택한 자료를 대조하고 있습니다.", padding=16).pack()
    progress = ttk.Progressbar(root, mode="indeterminate", length=260)
    progress.pack(padx=16, pady=(0, 16))
    progress.start()
    result = 2
    stopped = False

    def stop():
        nonlocal stopped
        if process.poll() is None and messagebox.askokcancel(
                "대조 중단", "현재 읽기 작업을 중단할까요? 결과 파일이 일부만 기록될 수 있습니다.", parent=root):
            try:
                process.terminate()
                stopped = True
                cancel.configure(state="disabled")
            except OSError:
                messagebox.showerror("중단 실패", "작업 종료 여부를 확인할 수 없습니다.", parent=root)

    cancel = ttk.Button(root, text="중단", command=stop)
    cancel.pack(pady=(0, 16))
    root.protocol("WM_DELETE_WINDOW", stop)
    root.deiconify()

    def poll():
        nonlocal result
        code = process.poll()
        if code is None:
            root.after(100, poll)
            return
        progress.stop()
        result = code if code in (0, 1, 2) else 2
        root.withdraw()
        if not stopped and code in (0, 1) and Path(output).is_file():
            status = "선택한 항목 일치" if code == 0 else "불일치 항목 발견"
            messagebox.showinfo(status, f"결과 파일: {output}\n실제 ERP 상태 검증은 별도입니다.", parent=root)
        else:
            result = 2
            messagebox.showerror("대조 완료 미확인", "기존 CLI 출력과 결과 파일 상태를 확인하세요. 자동 재실행하지 않습니다.", parent=root)
        root.destroy()

    root.after(100, poll)
    root.mainloop()
    return result


if __name__ == "__main__":
    raise SystemExit(main())

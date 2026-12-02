"""Builds the Australian offline voices that Claude Drive downloads.

The source is en_AU-librivox-medium by DataCraftsmanAustralia
(https://huggingface.co/DataCraftsmanAustralia/piper-en_AU-librivox-medium, CC BY 4.0),
a Piper model with ten speakers trained on public domain LibriVox recordings.

Moonshine, which runs the voices in the app, always asks a many-speaker model for speaker 0
and only opens ORT-format files. So each speaker becomes a model of its own with the speaker
fixed inside it, converted to ORT, with a config saying it has one speaker and the speech rate
the model's author recommends for that narrator.

    pip install onnx onnxruntime
    python scripts/australian-voices.py en_AU-librivox-medium.onnx out/

Upload out/* to the voices-en-au-1 release; OfflineVoice.AU_VOICES_URL points there.
"""
import copy
import json
import os
import subprocess
import sys

import onnx
from onnx import TensorProto, helper

NAMES = ["clancy", "bindi", "marlo", "kirra", "angus", "banjo", "flynn", "matilda", "tully", "willow"]
# From the model card: these narrators rush, so they are slowed down.
LENGTH_SCALE = {"clancy": 1.25, "tully": 1.25, "marlo": 1.08}


def main(src: str, out: str) -> None:
    os.makedirs(out, exist_ok=True)
    base = onnx.load(src)
    with open(src + ".json") as f:
        cfg = json.load(f)
    for i, name in enumerate(NAMES):
        model = copy.deepcopy(base)
        sid = next(x for x in model.graph.input if x.name == "sid")
        model.graph.input.remove(sid)
        model.graph.initializer.append(helper.make_tensor("sid", TensorProto.INT64, [1], [i]))
        stem = f"en_AU-{name}-medium"
        onnx.save(model, os.path.join(out, stem + ".onnx"))
        voice_cfg = dict(cfg)
        voice_cfg.update(num_speakers=1, speaker_id_map={}, default_speaker_id=0,
                         dataset=f"en_AU-librivox-medium speaker {i} ({name})")
        voice_cfg["inference"] = dict(cfg["inference"], length_scale=LENGTH_SCALE.get(name, 1.0))
        with open(os.path.join(out, stem + ".onnx.json"), "w") as f:
            json.dump(voice_cfg, f, ensure_ascii=False, indent=1)
    subprocess.run([sys.executable, "-m", "onnxruntime.tools.convert_onnx_models_to_ort", out,
                    "--optimization_style", "Runtime"], check=True)
    for name in os.listdir(out):
        path = os.path.join(out, name)
        if name.endswith(".with_runtime_opt.ort"):
            os.replace(path, path.replace(".with_runtime_opt.ort", ".ort"))
        elif name.endswith(".onnx") or name.startswith("required_operators"):
            os.remove(path)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])

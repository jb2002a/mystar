"""eval 모델, 시나리오 로더, 설정 리졸버 단위 테스트."""

import json
import tempfile
import unittest
from pathlib import Path

from scripts.eval.models import (
    load_local_properties,
    load_run_records,
    load_scenario_specs,
    parse_task_selection,
    resolve_attempt_dir,
    resolve_judge_config,
)


class ModelsTest(unittest.TestCase):
    """`scripts.eval.models` 동작 검증 테스트 케이스."""

    def test_load_repo_scenario_specs(self) -> None:
        specs = load_scenario_specs(Path("docs/evaluation/scenario_specs.json"))
        self.assertEqual(len(specs), 10)
        self.assertEqual(specs[0].task_index, 1)
        self.assertEqual(specs[0].eval_type, "adb")
        self.assertIsNotNone(specs[0].adb_check)
        assert specs[0].adb_check is not None
        self.assertEqual(specs[0].adb_check.kind, "voice_volume_max")
        self.assertTrue(specs[2].require_confirm)
        self.assertTrue(specs[5].require_confirm)
        self.assertTrue(specs[7].require_confirm)
        self.assertEqual(specs[2].eval_type, "screen")
        self.assertEqual(specs[5].eval_type, "screen")
        self.assertEqual(specs[7].eval_type, "screen")
        self.assertIsNone(specs[5].adb_check)
        self.assertIsNone(specs[7].adb_check)
        self.assertEqual(specs[2].optimal_steps, 9)
        self.assertTrue(all(s.eval_type in ("screen", "adb") for s in specs))
        self.assertTrue(specs[0].success_criteria)
        self.assertTrue(specs[0].grounded_criteria)
        self.assertIsNotNone(specs[6].adb_check)
        assert specs[6].adb_check is not None
        self.assertEqual(specs[6].adb_check.raw["baseline"], 1.0)

    def test_load_scenario_specs_rejects_invalid_eval_type(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            bad_spec = Path(tmp) / "scenario_specs.json"
            bad_spec.write_text(
                json.dumps(
                    {
                        "version": "1.1",
                        "scenarios": [
                            {
                                "task_index": 3,
                                "goal": "주문",
                                "eval_type": "hitl_confirm",
                                "require_confirm": True,
                                "optimal_steps": 5,
                                "success_criteria": "s",
                                "grounded_criteria": "g",
                            }
                        ],
                    }
                ),
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                load_scenario_specs(bad_spec)

    def test_parse_task_selection_supports_all_lists_and_ranges(self) -> None:
        avail = [1, 2, 3, 4, 5, 6]
        self.assertEqual(parse_task_selection("all", avail), avail)
        self.assertEqual(parse_task_selection("1,3,5", avail), [1, 3, 5])
        self.assertEqual(parse_task_selection("2-4,6", avail), [2, 3, 4, 6])
        self.assertEqual(parse_task_selection("1-3,2", avail), [1, 2, 3])
        with self.assertRaises(ValueError):
            parse_task_selection("99", avail)
        with self.assertRaises(ValueError):
            parse_task_selection("5-2", avail)
        with self.assertRaises(ValueError):
            parse_task_selection("", avail)

    def test_load_local_properties_unescapes_windows_sdk_dir(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            props_file = Path(tmp) / "local.properties"
            props_file.write_text(
                "# comment\n"
                "! another comment\n"
                "sdk.dir=C\\:\\\\Users\\\\dev\\\\AppData\\\\Local\\\\Android\\\\Sdk\n"
                "literal.colon=a\\\\:b\n"
                "LLM_MODEL=gpt-4.1\n",
                encoding="utf-8",
            )
            props = load_local_properties(props_file)
            self.assertEqual(props["sdk.dir"], r"C:\Users\dev\AppData\Local\Android\Sdk")
            self.assertEqual(props["literal.colon"], r"a\:b")
            self.assertEqual(props["LLM_MODEL"], "gpt-4.1")

    def test_load_local_properties_missing_file_returns_empty(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(load_local_properties(Path(tmp) / "missing.properties"), {})

    def test_resolve_judge_config_fallback_order(self) -> None:
        props = {"LLM_MODEL": "prop-m", "LLM_BASE_URL": "https://prop", "LLM_API_KEY": "prop-k"}
        env = {"LLM_MODEL": "env-llm-m", "EVAL_JUDGE_API_KEY": "env-judge-k"}
        cfg = resolve_judge_config(
            cli_model=None,
            cli_base_url="https://cli",
            cli_api_key=None,
            env=env,
            local_props=props,
        )
        self.assertEqual(cfg.model, "env-llm-m")
        self.assertEqual(cfg.base_url, "https://cli")
        self.assertEqual(cfg.api_key, "env-judge-k")

        # EVAL_JUDGE_* 환경변수가 LLM_* 환경변수보다 우선해야 한다.
        cfg2 = resolve_judge_config(
            cli_model=None,
            cli_base_url=None,
            cli_api_key=None,
            env={
                "EVAL_JUDGE_MODEL": "judge-m",
                "LLM_MODEL": "env-llm-m",
                "LLM_BASE_URL": "https://env-llm",
            },
            local_props=props,
        )
        self.assertEqual(cfg2.model, "judge-m")
        self.assertEqual(cfg2.base_url, "https://env-llm")
        self.assertEqual(cfg2.api_key, "prop-k")

    def test_resolve_judge_config_raises_when_required_field_empty(self) -> None:
        with self.assertRaises(ValueError):
            resolve_judge_config(
                cli_model="",
                cli_base_url="https://cli",
                cli_api_key="key",
                env={},
                local_props={},
            )
        with self.assertRaises(ValueError):
            resolve_judge_config(
                cli_model="m",
                cli_base_url=None,
                cli_api_key="key",
                env={"LLM_BASE_URL": "   "},
                local_props={},
            )
        with self.assertRaises(ValueError):
            resolve_judge_config(
                cli_model="m",
                cli_base_url="https://cli",
                cli_api_key=None,
                env={},
                local_props={},
            )

    def test_resolve_attempt_dir_auto_numbers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.assertEqual(resolve_attempt_dir(root, None), ("attempt_01", root / "attempt_01"))
            (root / "attempt_01").mkdir()
            (root / "attempt_03").mkdir()
            (root / "other_dir").mkdir()
            name, path = resolve_attempt_dir(root, None)
            self.assertEqual(name, "attempt_04")
            self.assertEqual(path, root / "attempt_04")
            explicit_name, explicit_path = resolve_attempt_dir(root, "exp_a")
            self.assertEqual(explicit_name, "exp_a")
            self.assertEqual(explicit_path, root / "exp_a")

    def test_load_run_records_sorts_by_task_and_attempt(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            for t, a, fname in [(10, 1, "10-1.json"), (2, 2, "2-2.json"), (2, 1, "b.json"), (2, 1, "a.json")]:
                p = base / f"scenario_{t}" / fname
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(
                    json.dumps(
                        {
                            "task_index": t,
                            "attempt": a,
                            "goal": f"g{t}",
                            "status": "FINISH",
                            "summary": "ok",
                            "error_message": None,
                            "duration_ms": 1000,
                            "final_package": "pkg",
                            "final_screen": "tree",
                            "rounds": [],
                            "adb_evidence": {"kind": "voice_volume_max"} if t == 10 else None,
                        }
                    ),
                    encoding="utf-8",
                )
            # scenario_* 하위라도 eval_report.json은 무시해야 한다.
            (base / "scenario_2" / "eval_report.json").write_text("{}", encoding="utf-8")

            records = load_run_records(base)
            self.assertEqual(
                [(r.task_index, r.attempt, r.file_path.name) for r in records],
                [(2, 1, "a.json"), (2, 1, "b.json"), (2, 2, "2-2.json"), (10, 1, "10-1.json")],
            )
            self.assertEqual(records[-1].adb_evidence, {"kind": "voice_volume_max"})

    def test_load_run_records_validates_required_fields(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            bad = base / "scenario_1" / "1-1.json"
            bad.parent.mkdir(parents=True)
            bad.write_text(json.dumps({"task_index": 1, "attempt": 1}), encoding="utf-8")
            with self.assertRaises(ValueError):
                load_run_records(base)

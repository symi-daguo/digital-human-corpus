"""契约一致性自检（2026-12-21，对齐《开源配套项目迭代建议》通用红线）。

- 公开文档 / 技能包 / DSH 插件文案里声明的 Agent 端点，必须在真实代码里有实现；
- 文档声明的上限、字段与代码常量一致；
- Agent API 只读（无 POST/PUT）、除 /health 外全部鉴权、未知租户 403；
- 仓库文档 / 插件文案不得出现内网 IP、个人目录、手机号、令牌样本。
"""
from __future__ import annotations

import json
import re
import subprocess
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SERVER = REPO / "server"
APP = REPO / "app" / "app" / "src" / "main" / "java" / "com" / "symi" / "digitalhuman"


class AgentApiContract(unittest.TestCase):
    def _agent_py(self) -> str:
        return (SERVER / "app" / "agent_api.py").read_text(encoding="utf-8")

    def test_skill_endpoints_exist(self):
        skill = (REPO / "skills" / "digital-human" / "SKILL.md").read_text(encoding="utf-8")
        declared = set(re.findall(r"/api/agent/([a-z0-9_{}/-]+)", skill))
        # SKILL 的正文里会引用端点说明，去掉带变量占位/标点的
        declared = {d.rstrip("/") for d in declared}
        src = self._agent_py()
        impl = set(re.findall(r'@router\.get\("/?([a-z0-9_{}/-]+)"\)', src))
        impl = {i.rstrip("/") for i in impl}
        for ep in ("health", "days", "report/{date}", "summary/{date}"):
            self.assertIn(ep, declared, f"SKILL.md 未声明 /api/agent/{ep}")
            self.assertIn(ep, impl, f"agent_api.py 未实现 /api/agent/{ep}")
        self.assertFalse(declared - impl, f"文档声明但代码没有的端点: {declared - impl}")

    def test_agent_api_is_readonly_and_authenticated(self):
        src = self._agent_py()
        self.assertNotRegex(src, r"@router\.(post|put|patch|delete)\(")
        blocks = re.split(r'(?=@router\.get\(")', src)
        for b in blocks[1:]:
            name = re.search(r'@router\.get\("([^"]+)"\)', b).group(1)
            fn = re.search(r"def\s+(\w+)\(", b).group(1)
            if name == "/health":
                continue
            self.assertIn("_check_agent_auth(authorization)", b,
                          f"{name} 必须走 Agent Token 鉴权")
            if "{date}" in name:
                self.assertIn("_require_date(date)", b, f"{name} 必须校验日期")
            self.assertIn("_resolve_tenant(tenant)", b, f"{name} 必须解析租户")
        self.assertIn("status_code=403", src, "未知租户必须 403")
        self.assertIn("status_code=401", src, "坏 Token 必须 401")

    def test_reported_limits_match_code(self):
        src = self._agent_py()
        max_rows = int(re.search(r"MAX_ROWS\s*=\s*(\d+)", src).group(1))
        default_rows = int(re.search(r"DEFAULT_ROWS\s*=\s*(\d+)", src).group(1))
        self.assertEqual((max_rows, default_rows), (200, 100))
        skill = (REPO / "skills" / "digital-human" / "SKILL.md").read_text(encoding="utf-8")
        self.assertRegex(skill, r"\*\*200\*\*|200")
        self.assertIn("since", skill)
        self.assertIn("next_since", (SERVER / "app" / "agent_api.py").read_text(encoding="utf-8"))


class DshPluginContract(unittest.TestCase):
    def setUp(self):
        self.plugin = REPO / "dsh-plugin"
        self.manifest = json.loads((self.plugin / "dsh-plugin.json").read_text(encoding="utf-8"))
        self.package = json.loads((self.plugin / "package.json").read_text(encoding="utf-8"))
        self.index = (self.plugin / "index.js").read_text(encoding="utf-8")
        self.readme = (self.plugin / "README.md").read_text(encoding="utf-8")

    def test_manifest_command_matches_register(self):
        cid = self.manifest["contributes"]["commands"][0]["id"]
        self.assertEqual(cid, "symi.corpus")
        self.assertIn(f"register('{cid}'", self.index)

    def test_plugin_api_paths_exist_on_phone_server(self):
        kotlin = (APP / "local" / "LocalApiServer.kt").read_text(encoding="utf-8")
        for path in ("/api/v1/report/{date}", "/api/v1/search", "/api/v1/segments"):
            self.assertIn(f'get("{path}")', kotlin, f"手机端缺少 {path}")
        for sub in ("today", "search", "recent"):
            self.assertIn(f"'{sub}'", self.index)
            self.assertIn(sub, self.readme)

    def test_package_versions_and_env_only(self):
        self.assertEqual(self.manifest["version"], self.package["version"])
        self.assertIn(f"symi-corpus-{self.package['version']}.tgz", self.readme)
        self.assertGreaterEqual(int(self.package["engines"]["node"].lstrip(">=")), 24)
        self.assertIn("process.env.SYMI_CORPUS_KEY", self.index)
        self.assertNotRegex(self.index, r"SYMI_CORPUS_KEY\s*=\s*['\"][0-9a-f]{16,}")


class RepoVersionAndPrivacy(unittest.TestCase):
    def test_version_files_consistent(self):
        r = subprocess.run(["bash", "tools/check-version.sh", "-q"], cwd=REPO,
                           capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertEqual((REPO / "VERSION").read_text().strip(),
                         (REPO / "skills" / "digital-human" / "SKILL.md")
                         .read_text(encoding="utf-8").split("**服务版本：", 1)[1].split("（", 1)[0])

    def test_no_sensitive_values_in_public_docs(self):
        """公开文档 / 插件文案红线：内网 IP、个人主目录、手机号、真实令牌形态。"""
        bad = re.compile(
            r"(?<!\d)(?:10\.\d{1,3}|192\.168|172\.(?:1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}"
            r"|/Users/[A-Za-z0-9_-]+"
            r"|(?<!\d)1[3-9]\d{9}(?!\d)"
            r"|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{20,}|sk-[A-Za-z0-9_-]{20,}"
        )
        paths = [REPO / "README.md", REPO / "CHANGELOG.md"]
        paths += sorted((REPO / "docs").glob("*.md"))
        paths += [REPO / "server" / "README.md", REPO / "skills" / "digital-human" / "SKILL.md",
                  REPO / "dsh-plugin" / "README.md", REPO / "dsh-plugin" / "index.js",
                  REPO / "dsh-plugin" / "dsh-plugin.json"]
        # 唯一豁免：测试夹具里使用的示例假号 13900000000
        allowed = {"13900000000"}
        hits = []
        for p in paths:
            text = p.read_text(encoding="utf-8", errors="ignore")
            for i, line in enumerate(text.splitlines(), 1):
                for m in bad.finditer(line):
                    if m.group(0) in allowed:
                        continue
                    hits.append(f"{p.relative_to(REPO)}:{i}: {m.group(0)}")
        self.assertFalse(hits, "公开文档出现敏感信息: " + "; ".join(hits[:10]))


if __name__ == "__main__":
    unittest.main()

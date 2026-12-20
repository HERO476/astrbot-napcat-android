import json
from datetime import datetime
from pathlib import Path

from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star
from astrbot.core.utils.astrbot_path import get_astrbot_data_path

PLUGIN_VERSION = 2
"""预置批次版本。新增人格时 +1，并在 handled 之外单独补插，避免覆盖用户改动。"""

STATE_FILENAME = "persona_preset_state.json"
"""预置状态文件，放在 AstrBot data 目录，App 升级后仍保留。"""

DEFAULT_PERSONA_ID = "可爱"


class PresetPersonas(Star):
    """首次启动预置 22 个中文人格，默认使用「可爱」。

    只补齐数据库中缺失的人格，不更新已存在的人格；已处理过的人格名记录在
    状态文件里，用户删除后不会被重新加回。
    """

    def __init__(self, context: Context):
        super().__init__(context)
        self.plugin_dir = Path(__file__).resolve().parent

    @filter.on_astrbot_loaded()
    async def seed_personas(self):
        try:
            await self._seed()
        except Exception as e:
            logger.error(f"[preset_personas] 预置人格失败，已跳过：{e}", exc_info=True)

    async def _seed(self):
        payload = json.loads(
            (self.plugin_dir / "personas.json").read_text(encoding="utf-8")
        )
        personas = payload.get("personas", [])
        if not personas:
            logger.warning("[preset_personas] personas.json 为空，跳过预置")
            return

        state_path = Path(get_astrbot_data_path()) / STATE_FILENAME
        state = {}
        if state_path.exists():
            try:
                state = json.loads(state_path.read_text(encoding="utf-8"))
            except json.JSONDecodeError:
                logger.warning("[preset_personas] 状态文件损坏，按首次预置处理")

        handled = set(state.get("handled", []))
        created, skipped = [], []

        for item in personas:
            persona_id = str(item.get("persona_id", "")).strip()
            if not persona_id or persona_id in handled:
                continue
            try:
                await self.context.persona_manager.get_persona(persona_id)
                skipped.append(persona_id)
            except ValueError:
                await self.context.persona_manager.create_persona(
                    persona_id=persona_id,
                    system_prompt=item["system_prompt"],
                    begin_dialogs=item.get("begin_dialogs") or None,
                    tools=item.get("tools"),
                    skills=item.get("skills"),
                    custom_error_message=item.get("custom_error_message"),
                    folder_id=item.get("folder_id"),
                    sort_order=item.get("sort_order", 0),
                )
                created.append(persona_id)
            handled.add(persona_id)

        default_applied = bool(state.get("default_applied", False))
        if not default_applied and await self._set_default_persona_if_unset():
            default_applied = True

        state.update(
            {
                "version": PLUGIN_VERSION,
                "handled": sorted(handled),
                "default_applied": default_applied,
                "updated_at": datetime.now().isoformat(timespec="seconds"),
            }
        )
        state_path.write_text(
            json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        logger.info(
            f"[preset_personas] 新增 {len(created)} 个，已存在跳过 {len(skipped)} 个："
            f"{', '.join(created) if created else '无'}"
        )

    async def _set_default_persona_if_unset(self) -> bool:
        """仅在默认人格仍是系统默认值（default/空）时改为「可爱」。"""
        cfg = self.context.get_config()
        runner = cfg.get("agent_runner") or {}
        runner_config = runner.get("config") or {}
        holder = (
            runner_config.setdefault("persona", {})
            if runner.get("runner_type") == "local"
            else runner_config
        )
        current = holder.get("persona_id")
        if current not in (None, "", "default"):
            return False
        holder["persona_id"] = DEFAULT_PERSONA_ID
        cfg.save_config()
        logger.info(f"[preset_personas] 默认人格已设为「{DEFAULT_PERSONA_ID}」")
        return True

import asyncio

from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star

ACTION_SET_FRIEND_ADD_REQUEST = "set_friend_add_request"
FRIEND_REQUEST_TYPE = "friend"
RETRY_INTERVAL_SECONDS = 10
RETRY_ATTEMPTS = 60


class AutoApproveFriend(Star):
    """自动同意 OneBot 好友请求（默认开启）。

    NapCat 4.18.41 没有"自动同意好友"的配置项，只有 set_friend_add_request
    这个手动动作，因此在 AstrBot 侧挂一个 OneBot request 事件处理函数：
    收到 request_type=friend 的事件就调用 set_friend_add_request 同意。

    配置项 auto_approve_friend 由 _conf_schema.json 定义，默认 true；
    用户显式改成 false 后插件不注册任何处理函数。

    适配器可能在插件加载时还没就绪（例如平台随后才启用），此时不锁定状态，
    而是定时重试；同一个 bot 实例只注册一次。
    """

    def __init__(self, context: Context, config: dict | None = None):
        super().__init__(context, config)
        self.config = config or {}
        self._bots: set[int] = set()
        self._retry: asyncio.Task | None = None

    @filter.on_astrbot_loaded()
    async def install(self):
        if not bool(self.config.get("auto_approve_friend", True)):
            logger.info("[auto_friend] auto_approve_friend=false，不启用自动同意")
            return
        registered = self._register_all()
        if registered:
            logger.info(f"[auto_friend] 已为 {registered} 个 aiocqhttp 适配器启用自动同意好友")
        else:
            logger.warning(
                f"[auto_friend] 暂未找到可用的 aiocqhttp 适配器，{RETRY_INTERVAL_SECONDS}s 后重试"
            )
            self._schedule_retry()

    def _register_all(self) -> int:
        registered = 0
        for inst in self.context.platform_manager.get_insts():
            try:
                platform_name = inst.meta().name
            except Exception:
                continue
            if platform_name != "aiocqhttp":
                continue
            bot = getattr(inst, "bot", None)
            if bot is None or id(bot) in self._bots:
                continue
            self._register(bot)
            self._bots.add(id(bot))
            registered += 1
        return registered

    def _schedule_retry(self) -> None:
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        if self._retry is not None and not self._retry.done():
            return
        self._retry = loop.create_task(self._retry_loop())

    async def _retry_loop(self) -> None:
        for _ in range(RETRY_ATTEMPTS):
            await asyncio.sleep(RETRY_INTERVAL_SECONDS)
            count = self._register_all()
            if count:
                logger.info(f"[auto_friend] 延迟注册成功：{count} 个 aiocqhttp 适配器")
                return
        logger.warning("[auto_friend] 重试结束仍未找到 aiocqhttp 适配器，自动同意未生效")

    async def terminate(self):
        if self._retry is not None and not self._retry.done():
            self._retry.cancel()

    def _register(self, bot) -> None:
        @bot.on_request()
        async def _auto_approve(event):
            if event.get("request_type") != FRIEND_REQUEST_TYPE:
                return
            flag = event.get("flag")
            if not flag:
                logger.warning("[auto_friend] 好友请求缺少 flag，跳过")
                return
            try:
                await bot.call_action(
                    ACTION_SET_FRIEND_ADD_REQUEST,
                    flag=str(flag),
                    approve=True,
                )
                logger.info(
                    f"[auto_friend] 已同意好友请求 user_id={event.get('user_id')} "
                    f"flag={flag}"
                )
            except Exception as e:
                logger.error(f"[auto_friend] 同意好友请求失败 flag={flag}: {e}")

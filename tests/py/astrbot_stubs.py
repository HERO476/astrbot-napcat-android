"""Minimal AstrBot stubs so the bundled plugins can be imported and exercised directly."""
import importlib.util
import sys
import types


def install_stubs():
    if "astrbot" in sys.modules:
        return sys.modules["astrbot"]

    astrbot = types.ModuleType("astrbot")
    api = types.ModuleType("astrbot.api")

    class Logger:
        def info(self, *args, **kwargs):
            pass

        def warning(self, *args, **kwargs):
            pass

        def error(self, *args, **kwargs):
            pass

        def debug(self, *args, **kwargs):
            pass

    api.logger = Logger()

    filter_mod = types.ModuleType("astrbot.api.event.filter")
    event_mod = types.ModuleType("astrbot.api.event")

    class CustomFilter:
        def __init__(self, raise_error=True, **kwargs):
            self.raise_error = raise_error

    class EventMessageType:
        GROUP_MESSAGE = "GROUP_MESSAGE"
        PRIVATE_MESSAGE = "PRIVATE_MESSAGE"

    def event_message_type(kind):
        def deco(fn):
            fn._event_message_type = kind
            return fn
        return deco

    def custom_filter(cls):
        def deco(fn):
            fn._custom_filter = cls
            return fn
        return deco

    def on_llm_request():
        def deco(fn):
            fn._on_llm_request = True
            return fn
        return deco

    def on_decorating_result():
        def deco(fn):
            fn._on_decorating_result = True
            return fn
        return deco

    filter_mod.CustomFilter = CustomFilter
    filter_mod.EventMessageType = EventMessageType
    filter_mod.event_message_type = event_message_type
    filter_mod.custom_filter = custom_filter
    filter_mod.on_llm_request = on_llm_request
    filter_mod.on_decorating_result = on_decorating_result
    event_mod.filter = filter_mod
    api.event = event_mod

    star_mod = types.ModuleType("astrbot.api.star")

    class Context:
        pass

    class Star:
        def __init__(self, context):
            self.context = context

    star_mod.Context = Context
    star_mod.Star = Star

    sys.modules["astrbot"] = astrbot
    sys.modules["astrbot.api"] = api
    sys.modules["astrbot.api.event"] = event_mod
    sys.modules["astrbot.api.event.filter"] = filter_mod
    sys.modules["astrbot.api.star"] = star_mod
    return astrbot


def load_plugin(path, module_name):
    install_stubs()
    spec = importlib.util.spec_from_file_location(module_name, str(path))
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module

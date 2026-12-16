import requests
from jinja2 import Environment, select_autoescape

PAGE = Environment(autoescape=select_autoescape(default=True)).from_string(
    "<ul>{% for code, rate in rates.items() %}<li>{{ code }}: {{ '%.2f' % rate }}</li>{% endfor %}</ul>"
)


def render(rates: dict[str, float]) -> str:
    return PAGE.render(rates=rates)


def rates_url(base: str, currency: str) -> str:
    return requests.Request("GET", f"{base}/rates", params={"currency": currency}).prepare().url

from jinja2 import Environment, Markup

TEMPLATE = Environment(autoescape=True).from_string("<p>Dear {{ name }},</p>{{ footer }}")


def invoice_mail(name: str) -> str:
    return TEMPLATE.render(name=name, footer=Markup("<hr>"))

from rates.page import rates_url, render


def test_renders_and_escapes():
    assert render({"EUR": 1.0, "<b>": 2.5}) == "<ul><li>EUR: 1.00</li><li>&lt;b&gt;: 2.50</li></ul>"


def test_builds_the_url():
    assert rates_url("https://rates.example", "EUR") == "https://rates.example/rates?currency=EUR"

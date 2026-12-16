from mailer.invoice import invoice_mail


def test_escapes_the_name_but_not_the_footer():
    assert invoice_mail("A & B") == "<p>Dear A &amp; B,</p><hr>"

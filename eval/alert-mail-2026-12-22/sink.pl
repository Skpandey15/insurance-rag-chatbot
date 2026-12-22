# Test double: "smtp" accepts mail and prints it; "metrics" answers a Prometheus scrape as one healthy copy of the chatbot.
use strict; use warnings; use IO::Socket::INET; $| = 1;
my $mode = shift; my $port = $mode eq 'smtp' ? 2525 : 8765;
my $server = IO::Socket::INET->new(LocalPort => $port, Listen => 10, ReuseAddr => 1) or die "listen: $!";
print "listening $mode on $port\n";
while (my $c = $server->accept) {
    if ($mode eq 'metrics') {
        while (my $l = <$c>) { last if $l =~ /^\r?\n$/ }
        my $b = "jvm_info 1\n";
        print $c "HTTP/1.1 200 OK\r\nContent-Type: text/plain; version=0.0.4\r\nContent-Length: ", length $b, "\r\nConnection: close\r\n\r\n$b";
    } else {
        print $c "220 sink ESMTP\r\n";
        while (my $l = <$c>) {
            if    ($l =~ /^(EHLO|HELO)/i) { print $c "250 sink\r\n" }
            elsif ($l =~ /^DATA/i) { print $c "354 go\r\n"; print "=====MAIL=====\n";
                while (my $d = <$c>) { last if $d =~ /^\.\r?\n$/; print $d } print "=====END=====\n"; print $c "250 ok\r\n" }
            elsif ($l =~ /^QUIT/i) { print $c "221 bye\r\n"; last }
            else { print $l if $l =~ /^(MAIL|RCPT)/i; print $c "250 ok\r\n" }
        }
    }
    close $c;
}

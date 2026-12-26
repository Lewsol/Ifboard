using System.Net;
using System.Net.Http;
using System.Text;
using System.Text.RegularExpressions;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class RelayDeployerTests
{
    private sealed class FakeHandler(Func<HttpRequestMessage, string, HttpResponseMessage> responder) : HttpMessageHandler
    {
        public List<(string Call, string Body, string? Auth)> Calls { get; } = [];

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var body = request.Content != null ? await request.Content.ReadAsStringAsync(cancellationToken) : "";
            var auth = request.Headers.TryGetValues("Authorization", out var vals) ? vals.FirstOrDefault() : null;
            var path = request.RequestUri?.AbsolutePath ?? "";
            Calls.Add(($"{request.Method} {path}", body, auth));
            return responder(request, body);
        }
    }

    private static HttpResponseMessage JsonResp(HttpStatusCode code, string json) =>
        new(code) { Content = new StringContent(json, Encoding.UTF8, "application/json") };

    [Fact]
    public async Task FirstDeployUploadsWithMigrationAndEnablesSubdomain()
    {
        var handler = new FakeHandler((req, _) =>
        {
            var what = $"{req.Method} {req.RequestUri!.AbsolutePath}";
            return what switch
            {
                "GET /accounts" => JsonResp(HttpStatusCode.OK, """{"success":true,"result":[{"id":"acc","name":"Me"}]}"""),
                "GET /accounts/acc/workers/scripts" => JsonResp(HttpStatusCode.OK, """{"success":true,"result":[]}"""),
                "GET /accounts/acc/workers/subdomain" => JsonResp(HttpStatusCode.OK, """{"success":true,"result":{"subdomain":"someone"}}"""),
                _ => JsonResp(HttpStatusCode.OK, """{"success":true,"result":{}}""")
            };
        });

        using var http = new HttpClient(handler);
        var deployer = new RelayDeployer(" tok\n", "export default {}"u8.ToArray(), http, "https://fake.cf");

        var accounts = await deployer.GetAccountsAsync();
        Assert.Single(accounts);
        Assert.Equal("acc", accounts[0].Id);

        var url = await deployer.DeployAsync(accounts[0]);
        Assert.Equal("https://ifboard-relay.someone.workers.dev", url);

        Assert.All(handler.Calls, c => Assert.Equal("Bearer tok", c.Auth));
        var put = Assert.Single(handler.Calls, c => c.Call == "PUT /accounts/acc/workers/scripts/ifboard-relay");
        Assert.Contains("\"new_sqlite_classes\":[\"Room\"]", put.Body);
        Assert.Contains("\"class_name\":\"Room\"", put.Body);
        Assert.Contains("application/javascript+module", put.Body);
        Assert.Contains("export default {}", put.Body);

        var last = handler.Calls[^1];
        Assert.Equal("POST /accounts/acc/workers/scripts/ifboard-relay/subdomain", last.Call);
        Assert.Contains("\"enabled\":true", last.Body);
    }

    [Fact]
    public async Task UpdateSkipsMigrationAndNewAccountCreatesSubdomain()
    {
        var handler = new FakeHandler((req, _) =>
        {
            var what = $"{req.Method} {req.RequestUri!.AbsolutePath}";
            return what switch
            {
                "GET /accounts" => JsonResp(HttpStatusCode.OK, """{"success":true,"result":[{"id":"acc","name":"Me"}]}"""),
                "GET /accounts/acc/workers/scripts" => JsonResp(HttpStatusCode.OK, """{"success":true,"result":[{"id":"other"},{"id":"ifboard-relay","migration_tag":"v1"}]}"""),
                "GET /accounts/acc/workers/subdomain" => JsonResp(HttpStatusCode.NotFound, """{"success":false,"errors":[{"code":10007,"message":"no subdomain"}]}"""),
                _ => JsonResp(HttpStatusCode.OK, """{"success":true,"result":{}}""")
            };
        });

        using var http = new HttpClient(handler);
        var deployer = new RelayDeployer("tok", "export default {}"u8.ToArray(), http, "https://fake.cf");
        var accounts = await deployer.GetAccountsAsync();
        var url = await deployer.DeployAsync(accounts[0]);

        Assert.Matches(new Regex(@"^https://ifboard-relay\.ifb-[a-z0-9]{10}\.workers\.dev$"), url);
        Assert.Contains(handler.Calls, c => c.Call == "PUT /accounts/acc/workers/subdomain");
        var put = Assert.Single(handler.Calls, c => c.Call == "PUT /accounts/acc/workers/scripts/ifboard-relay");
        Assert.DoesNotContain("migrations", put.Body);
    }

    [Fact]
    public async Task BadTokenReturnsFriendlyMessage()
    {
        var handler = new FakeHandler((_, _) =>
            JsonResp(HttpStatusCode.Forbidden, """{"success":false,"errors":[{"code":10000,"message":"Authentication error"}]}"""));
        using var http = new HttpClient(handler);
        var deployer = new RelayDeployer("bad", "x"u8.ToArray(), http, "https://fake.cf");

        var ex = await Assert.ThrowsAnyAsync<InvalidOperationException>(() => deployer.GetAccountsAsync());
        Assert.StartsWith("令牌不对", ex.Message);
    }

    [Fact]
    public async Task IsUpChecksHealthBody()
    {
        var handler = new FakeHandler((req, _) =>
            req.RequestUri!.AbsoluteUri.Contains("good")
                ? new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("ifboard relay ok v2") }
                : new HttpResponseMessage(HttpStatusCode.ServiceUnavailable));

        using var http = new HttpClient(handler);
        var deployer = new RelayDeployer("tok", "x"u8.ToArray(), http, "https://fake.cf");

        Assert.True(await deployer.IsUpAsync("https://good.workers.dev"));
        Assert.False(await deployer.IsUpAsync("https://bad.workers.dev"));
    }

    [Fact]
    public async Task SelfHostedVerifiesDomainBeforeAccessKey()
    {
        const string origin = "https://relay.example.org";
        var key = new string('a', 64);
        Assert.Equal(origin, SyncInvite.ServerOrigin(" relay.example.org "));
        Assert.Equal(origin, SyncInvite.ServerOrigin(origin + "/"));
        Assert.Equal(origin + ":8443", SyncInvite.ServerOrigin("relay.example.org:8443"));
        foreach (var value in new[] { "", $"{origin}/ifboard/{key}", origin + "?x=1", "https://name@relay.example.org", origin + "/path" })
            Assert.Null(SyncInvite.ServerOrigin(value));
        Assert.Null(SyncInvite.SelfHostedUrl(origin, ""));
        Assert.Null(SyncInvite.SelfHostedUrl(origin, key[1..]));
        Assert.Null(SyncInvite.SelfHostedUrl(origin, new string('z', 64)));

        var handler = new FakeHandler((req, _) =>
        {
            var path = req.RequestUri!.AbsolutePath;
            if (path == "/ifboard/health") return JsonResp(HttpStatusCode.OK, "ifboard relay ready\n");
            return path == $"/ifboard/{key}/health" ? JsonResp(HttpStatusCode.OK, "ifboard relay ok\n")
                : new HttpResponseMessage(HttpStatusCode.NotFound);
        });
        using var http = new HttpClient(handler);
        var deployer = new RelayDeployer("", [], http);
        Assert.True(await deployer.IsUpAsync(origin, serverOnly: true));
        Assert.Equal("GET /ifboard/health", Assert.Single(handler.Calls).Call);
        Assert.False(await deployer.IsUpAsync(origin + "/ifboard"));
        Assert.False(await deployer.IsUpAsync(origin + "/ifboard/" + new string('b', 64)));
        Assert.True(await deployer.IsUpAsync(SyncInvite.SelfHostedUrl(origin, key)!));
        Assert.Equal($"GET /ifboard/{key}/health", handler.Calls[^1].Call);
    }

    [Fact]
    public void EmbeddedRelayScriptIsLinkedFromRepository()
    {
        var bytes = RelayDeployer.LoadEmbeddedScript();
        Assert.True(bytes.Length > 1000);
        var text = Encoding.UTF8.GetString(bytes);
        Assert.Contains("class Room", text);
    }
}

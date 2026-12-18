import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

String stage = args[0]
String base = props.getProperty('baseUrl')
String group = props.getProperty('group')
String scenario = props.getProperty('scenario')
Path root = Path.of(props.getProperty('projectRoot'))
String draft = '/api/v1/me/opening-report/draft'
String login = 'DOCLOAD-' + group + '-' + (ctx.threadNum + 1)
def client = props.computeIfAbsent('paperly.load.client') {
    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
}
def json = new JsonSlurper()
def call = { String method, String path, byte[] body = null, String type = null, Map headers = [:] ->
    def request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30))
    if (vars.get('cookie')) request.header('Cookie', vars.get('cookie'))
    if (vars.get('csrf') && method != 'GET') request.header(vars.get('csrfHeader'), vars.get('csrf'))
    if (type) request.header('Content-Type', type)
    headers.each { key, value -> request.header(key as String, value as String) }
    def publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)
    def response = client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofByteArray())
    response.headers().allValues('Set-Cookie').findAll { it.startsWith('PAPERLY_SESSION=') || it.startsWith('SESSION=') }.each {
        vars.put('cookie', it.split(';', 2)[0])
    }
    int expected = headers.containsKey('Range') ? 206 : 200
    assert response.statusCode() == expected : "${method} ${path} HTTP ${response.statusCode()} ${new String(response.body(), StandardCharsets.UTF_8).take(500)}"
    return response.body()
}
def jsonRequest = { String method, String path, Map data = null ->
    byte[] payload = data == null ? null : JsonOutput.toJson(data).getBytes(StandardCharsets.UTF_8)
    json.parse(call(method, path, payload, payload == null ? null : 'application/json'))
}
def upload = { String method, String path, Path source ->
    String boundary = 'PaperLy-' + UUID.randomUUID()
    def body = new ByteArrayOutputStream()
    body.write(("--${boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"${source.fileName}\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8))
    Files.copy(source, body)
    body.write("\r\n--${boundary}--\r\n".getBytes(StandardCharsets.UTF_8))
    json.parse(call(method, path, body.toByteArray(), "multipart/form-data; boundary=${boundary}"))
}
def uploadSections = {
    for (section in ['rationale', 'objectives', 'design', 'features', 'conditions']) {
        def saved = upload('PUT', draft + "/sections/${section}?expectedRevision=" + vars.get('revision'),
                root.resolve("examples/sections/${section}.docx"))
        vars.put('revision', saved.revision.toString())
    }
}

// Keep preparation outside the measured burst and avoid loading 100 Word parsers
// while setting up the already-uploaded scenario.
def prepareSlots = stage == 'prepare' ? props.computeIfAbsent('paperly.load.prepareSlots') {
    new Semaphore(8, true)
} : null
boolean preparing = false
try {
    if (prepareSlots != null) {
        prepareSlots.acquire()
        preparing = true
    }
    switch (stage) {
        case 'prepare':
            def csrf = jsonRequest('GET', '/api/v1/auth/csrf')
            vars.put('csrfHeader', csrf.headerName)
            vars.put('csrf', csrf.token)
            jsonRequest('POST', '/api/v1/auth/login', [loginName: login, password: '123456'])
            vars.put('csrf', jsonRequest('GET', '/api/v1/auth/csrf').token)
            def created = jsonRequest('POST', draft)
            def basic = jsonRequest('PATCH', draft + '/basic-info', [
                expectedRevision: created.revision, topic: "排版测试 ${login}", reportDate: '2026-12-18'
            ])
            if (scenario != 'upload') {
                def preview = upload('POST', draft + '/courses/preview', Path.of(props.getProperty('courseFile')))
                assert preview.canConfirm : 'Synthetic courses could not be imported'
                def courses = jsonRequest('POST', draft + '/courses/confirm', [
                    previewId: preview.previewId, expectedRevision: basic.revision
                ])
                def plan = jsonRequest('PUT', draft + '/plan', [
                    expectedRevision: courses.revision,
                    plans: [[startDate: '2026-12-18', endDate: '2027-01-18', work: '研究与开发', outcome: '完整系统']]
                ])
                vars.put('revision', plan.revision.toString())
                uploadSections()
            } else {
                vars.put('revision', basic.revision.toString())
            }
            break
        case 'burst':
            if (scenario == 'upload') {
                def preview = upload('POST', draft + '/courses/preview', Path.of(props.getProperty('courseFile')))
                assert preview.canConfirm
                def courses = jsonRequest('POST', draft + '/courses/confirm', [
                    previewId: preview.previewId, expectedRevision: vars.get('revision').toLong()
                ])
                def plan = jsonRequest('PUT', draft + '/plan', [
                    expectedRevision: courses.revision,
                    plans: [[startDate: '2026-12-18', endDate: '2027-01-18', work: '研究与开发', outcome: '完整系统']]
                ])
                vars.put('revision', plan.revision.toString())
                uploadSections()
            }
            break
        case 'accept':
            def request = [expectedRevision: vars.get('revision').toLong()]
            def job = jsonRequest('POST', draft + '/document-jobs', request)
            assert job.id && job.status in ['QUEUED', 'RUNNING'] : job
            vars.put('jobId', job.id.toString())
            break
        case 'complete':
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(props.getProperty('timeout', '900').toLong())
            def job
            while (System.nanoTime() < deadline) {
                Thread.sleep(ThreadLocalRandom.current().nextLong(2500, 5500))
                job = jsonRequest('GET', '/api/v1/document-jobs/' + vars.get('jobId'))
                if (job.status in ['FAILED', 'SUCCEEDED']) break
            }
            assert job?.status == 'SUCCEEDED' && job.pdfFileId && job.wordFileId && !job.stale : job
            byte[] pdf = call('GET', '/api/v1/files/' + job.pdfFileId, null, null, [Range: 'bytes=0-3'])
            byte[] word = call('GET', '/api/v1/files/' + job.wordFileId, null, null, [Range: 'bytes=0-3'])
            assert new String(pdf, StandardCharsets.US_ASCII) == '%PDF'
            assert word.length == 4 && word[0] == 80 && word[1] == 75
            break
        default:
            throw new IllegalArgumentException(stage)
    }
    SampleResult.setResponseCodeOK()
    SampleResult.setSuccessful(true)
} catch (Exception | AssertionError error) {
    SampleResult.setSuccessful(false)
    SampleResult.setResponseCode('FAILED')
    SampleResult.setResponseMessage(error.message?.take(700) ?: error.class.simpleName)
    log.warn("Document load ${group} ${login}/${stage}: ${error.message}")
} finally {
    if (preparing) prepareSlots.release()
}

package no.nav.melosysskattehendelser.controller

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import org.springframework.cache.concurrent.ConcurrentMapCacheManager
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import no.nav.melosysskattehendelser.LoggingTestUtils
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import no.nav.melosysskattehendelser.domain.Periode
import no.nav.melosysskattehendelser.domain.Person
import no.nav.melosysskattehendelser.domain.PersonRepository
import no.nav.melosysskattehendelser.melosys.MelosysSkatteHendelse
import no.nav.melosysskattehendelser.melosys.producer.SkattehendelserProducerFake
import no.nav.melosysskattehendelser.prosessering.JobConfirmationService
import no.nav.melosysskattehendelser.skatt.PensjonsgivendeInntekt
import no.nav.melosysskattehendelser.skatt.PensjonsgivendeInntektRequest
import no.nav.melosysskattehendelser.skatt.PensjonsgivendeInntektResponse
import no.nav.melosysskattehendelser.prosessering.SkatteHendelsePubliseringOptions
import no.nav.melosysskattehendelser.skatt.sigrun.SigrunOppslagUtenomCache
import no.nav.melosysskattehendelser.skatt.sigrun.SigrunPensjonsgivendeInntektConsumer
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import java.time.Duration
import java.time.LocalDate

class AdminControllerTest {
    private val jobConfirmationService = mockk<JobConfirmationService>(relaxed = true)
    private val personRepository = mockk<PersonRepository>()
    private val skattehendelserProducer = SkattehendelserProducerFake()
    private val pensjonsgivendeInntektConsumer = mockk<SigrunPensjonsgivendeInntektConsumer>()
    private val cacheManager = ConcurrentMapCacheManager("pensjonsgivendeInntekt")
    private val tidsfrist = Duration.ofSeconds(10)
    private val controller = AdminController(
        mockk(relaxed = true),
        personRepository,
        mockk(relaxed = true),
        mockk(relaxed = true),
        skattehendelserProducer,
        jobConfirmationService,
        SigrunOppslagUtenomCache(pensjonsgivendeInntektConsumer, cacheManager, tidsfrist),
    )

    private fun personMedPeriode2025() = Person(id = 7, ident = "12345678901").apply {
        perioder.add(Periode(person = this, fom = LocalDate.of(2025, 1, 1), tom = LocalDate.of(2025, 12, 31)))
    }

    @Test
    fun `publiserer melding for person med person-id som nøkkel`() {
        every { personRepository.findPersonById(7) } returns personMedPeriode2025()


        val respons = controller.lagKafkaMeldingForPerson("7", "2025", "ny")


        respons.statusCode shouldBe HttpStatus.OK
        respons.body shouldBe "Melding publisert for person 7, gjelderPeriode 2025"
        skattehendelserProducer.hendelser.single() shouldBe MelosysSkatteHendelse("2025", "12345678901", "ny")
        skattehendelserProducer.personIder.single() shouldBe 7L
    }

    @Test
    fun `publisering uten person logger ikke fødselsnummer`() {
        LoggingTestUtils.withLogCapture { logg ->
            controller.lagKafkaMelding(MelosysSkatteHendelse("2025", "12345678901", "ny"))

            logg.forEach { it.formattedMessage shouldNotContain "12345678901" }
        }
        skattehendelserProducer.hendelser.single().identifikator shouldBe "12345678901"
    }

    @Test
    fun `oppslag i Sigrun gir ordningene uten fødselsnummer`() {
        every { personRepository.findPersonById(7) } returns personMedPeriode2025()
        val ordning = PensjonsgivendeInntekt("FASTLAND", "2026-08-14", "500000", null, null, null)
        every {
            pensjonsgivendeInntektConsumer.hentUtenCache(PensjonsgivendeInntektRequest("2025", "12345678901"), tidsfrist)
        } returns PensjonsgivendeInntektResponse(
            norskPersonidentifikator = "12345678901", inntektsaar = "2025", pensjonsgivendeInntekt = listOf(ordning)
        )


        val respons = controller.hentPensjonsgivendeInntekt("7", "2025")


        respons.statusCode shouldBe HttpStatus.OK
        respons.body shouldBe PensjonsgivendeInntektOppslag(7, "2025", funnet = true, ordninger = listOf(ordning))
        respons.body.toString() shouldNotContain "12345678901"
    }

    @Test
    fun `oppslaget går utenom cachen nattjobben bruker`() {
        every { personRepository.findPersonById(7) } returns personMedPeriode2025()
        val cache = cacheManager.getCache("pensjonsgivendeInntekt")!!
        val nøkkel = SigrunPensjonsgivendeInntektConsumer.cachenokkel(PensjonsgivendeInntektRequest("2025", "12345678901"))
        var cacheVedKall: Any? = "ikke kalt"
        every { pensjonsgivendeInntektConsumer.hentUtenCache(any(), any()) } answers {
            cacheVedKall = cache.get(nøkkel)
            PensjonsgivendeInntektResponse(slettet = true, norskPersonidentifikator = "12345678901", inntektsaar = "2025")
        }
        cache.put(nøkkel, "gammelt svar")


        controller.hentPensjonsgivendeInntekt("7", "2025")


        cacheVedKall.shouldBeNull()
        cache.get(nøkkel).shouldBeNull()
    }

    @Test
    fun `oppslaget sender inntektsåret videre til Sigrun`() {
        every { personRepository.findPersonById(7) } returns personMedPeriode2025()
        every { pensjonsgivendeInntektConsumer.hentUtenCache(any(), any()) } returns PensjonsgivendeInntektResponse(
            slettet = true, norskPersonidentifikator = "12345678901", inntektsaar = "2024"
        )


        controller.hentPensjonsgivendeInntekt("7", "2024")


        verify { pensjonsgivendeInntektConsumer.hentUtenCache(PensjonsgivendeInntektRequest("2024", "12345678901"), tidsfrist) }
    }

    @Test
    fun `oppslaget logger ikke fødselsnummer`() {
        every { personRepository.findPersonById(7) } returns personMedPeriode2025()
        every { pensjonsgivendeInntektConsumer.hentUtenCache(any(), any()) } returns PensjonsgivendeInntektResponse(
            slettet = true, norskPersonidentifikator = "12345678901", inntektsaar = "2025"
        )


        LoggingTestUtils.withLogCapture { logg ->
            controller.hentPensjonsgivendeInntekt("7", "2025")

            logg.map { it.formattedMessage }.filter { it.contains("pensjonsgivende inntekt for person 7") }.shouldHaveSize(1)
            logg.forEach { it.formattedMessage shouldNotContain "12345678901" }
        }
    }

    @Test
    fun `404 fra Sigrun gir funnet false`() {
        every { personRepository.findPersonById(7) } returns personMedPeriode2025()
        every { pensjonsgivendeInntektConsumer.hentUtenCache(any(), any()) } returns PensjonsgivendeInntektResponse(
            slettet = true, norskPersonidentifikator = "12345678901", inntektsaar = "2025"
        )


        val respons = controller.hentPensjonsgivendeInntekt("7", "2025")


        respons.body shouldBe PensjonsgivendeInntektOppslag(7, "2025", funnet = false, ordninger = emptyList())
    }

    @Test
    fun `oppslag for ukjent person gir 404 uten kall til Sigrun`() {
        every { personRepository.findPersonById(7) } returns null


        val respons = controller.hentPensjonsgivendeInntekt("7", "2025")


        respons.statusCode shouldBe HttpStatus.NOT_FOUND
        verify(exactly = 0) { pensjonsgivendeInntektConsumer.hentUtenCache(any(), any()) }
    }

    @Test
    fun `oppslag med ugyldig inntektsår gir 400`() {
        val respons = controller.hentPensjonsgivendeInntekt("7", "25")


        respons.statusCode shouldBe HttpStatus.BAD_REQUEST
        verify(exactly = 0) { pensjonsgivendeInntektConsumer.hentUtenCache(any(), any()) }
    }

    @Test
    fun `ukjent person gir 404`() {
        every { personRepository.findPersonById(7) } returns null


        val respons = controller.lagKafkaMeldingForPerson("7", "2025", "ny")


        respons.statusCode shouldBe HttpStatus.NOT_FOUND
        skattehendelserProducer.hendelser.shouldBeEmpty()
    }

    @Test
    fun `publiserer melding når personen er oppgitt med fødselsnummer`() {
        every { personRepository.findPersonByIdent("12345678901") } returns personMedPeriode2025()


        val respons = controller.lagKafkaMeldingForPerson("12345678901", "2025", "ny")


        respons.statusCode shouldBe HttpStatus.OK
        respons.body shouldBe "Melding publisert for person 7, gjelderPeriode 2025"
        skattehendelserProducer.personIder.single() shouldBe 7L
    }

    @Test
    fun `henter person med fødselsnummer`() {
        every { personRepository.findPersonByIdent("12345678901") } returns personMedPeriode2025()


        val respons = controller.getPerson("12345678901")


        respons.statusCode shouldBe HttpStatus.OK
        (respons.body as Map<*, *>)["id"] shouldBe 7L
    }

    @Test
    fun `ukjent fødselsnummer gir 404 med forklaring uten fødselsnummeret`() {
        every { personRepository.findPersonByIdent("12345678901") } returns null


        val respons = controller.lagKafkaMeldingForPerson("12345678901", "2025", "ny")


        respons.statusCode shouldBe HttpStatus.NOT_FOUND
        respons.body shouldBe "Fant ingen person med dette fødselsnummeret/d-nummeret"
        verify(exactly = 0) { personRepository.findPersonById(any()) }
        skattehendelserProducer.hendelser.shouldBeEmpty()
    }

    @Test
    fun `ukjent intern person-ID gir 404 med forklaring`() {
        every { personRepository.findPersonById(7) } returns null


        val respons = controller.getPerson("7")


        respons.statusCode shouldBe HttpStatus.NOT_FOUND
        respons.body shouldBe "Fant ingen person med intern person-ID 7"
    }

    @Test
    fun `id som verken er tall eller fødselsnummer gir 404 med forklaring`() {
        val respons = controller.hentPensjonsgivendeInntekt("abc", "2025")


        respons.statusCode shouldBe HttpStatus.NOT_FOUND
        respons.body shouldBe "Ugyldig id: bruk intern person-ID eller fødselsnummer/d-nummer (11 siffer)"
        verify(exactly = 0) { pensjonsgivendeInntektConsumer.hentUtenCache(any(), any()) }
    }

    @Test
    fun `person uten periode i året gir 400`() {
        every { personRepository.findPersonById(7) } returns personMedPeriode2025()


        val respons = controller.lagKafkaMeldingForPerson("7", "2024", "ny")


        respons.statusCode shouldBe HttpStatus.BAD_REQUEST
        respons.body shouldBe "Person 7 har ingen periode i 2024"
        skattehendelserProducer.hendelser.shouldBeEmpty()
    }

    @Test
    fun `gjelderPeriode som ikke er et årstall gir 400`() {
        val respons = controller.lagKafkaMeldingForPerson("7", "25", "ny")


        respons.statusCode shouldBe HttpStatus.BAD_REQUEST
        respons.body shouldBe "gjelderPeriode må være et årstall"
        skattehendelserProducer.hendelser.shouldBeEmpty()
    }

    @Test
    fun `fraDato og fraSekvensnummer sammen gir 400 før bekreftelseskoden`() {
        every { jobConfirmationService.isValid(any()) } returns false


        val respons = controller.startHendelseProsessering(
            SkatteHendelsePubliseringOptions(fraDato = LocalDate.of(2025, 1, 1), fraSekvensnummer = 5)
        )


        respons.statusCode shouldBe HttpStatus.BAD_REQUEST
        respons.body shouldBe "fraDato og fraSekvensnummer kan ikke brukes sammen"
        verify(exactly = 0) { jobConfirmationService.generateToken() }
    }

    @Test
    fun `fraSekvensnummer 0 gir 400 før bekreftelseskoden`() {
        every { jobConfirmationService.isValid(any()) } returns false


        val respons = controller.startHendelseProsessering(SkatteHendelsePubliseringOptions(fraSekvensnummer = 0))


        respons.statusCode shouldBe HttpStatus.BAD_REQUEST
        respons.body shouldBe "fraSekvensnummer må være større enn 0"
        verify(exactly = 0) { jobConfirmationService.generateToken() }
    }
}

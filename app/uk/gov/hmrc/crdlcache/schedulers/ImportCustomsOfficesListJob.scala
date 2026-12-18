/*
 * Copyright 2025 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.crdlcache.schedulers

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.{ActorAttributes, DelayOverflowStrategy, Supervision}
import org.mongodb.scala.ClientSession
import org.quartz.{Job, JobExecutionContext}
import play.api.Logging
import uk.gov.hmrc.crdlcache.config.JobConfig.CustomsOfficeListJob
import uk.gov.hmrc.crdlcache.config.JobConfig
import uk.gov.hmrc.crdlcache.connectors.DpsConnector
import uk.gov.hmrc.crdlcache.models.CustomsOfficeListsInstruction.{
  RecordMissingCustomsOffice,
  UpsertCustomsOffice
}
import uk.gov.hmrc.crdlcache.models.{CustomsOffice, CustomsOfficeListsInstruction, Domain, DomainPhase, Phase}
import uk.gov.hmrc.crdlcache.repositories.CustomsOfficeListsRepository
import uk.gov.hmrc.mongo.MongoComponent
import uk.gov.hmrc.mongo.lock.{LockService, MongoLockRepository}
import uk.gov.hmrc.mongo.transaction.{TransactionConfiguration, Transactions}

import java.time.{Clock, Instant, LocalDate, ZoneOffset}
import javax.inject.{Inject, Singleton}
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

class ImportCustomsOfficesListJob @Inject() (
  jobConfig: JobConfig.CustomsOfficeListJob,
  val mongoComponent: MongoComponent,
  val lockRepository: MongoLockRepository,
  customsOfficeListsRepository: CustomsOfficeListsRepository,
  dpsConnector: DpsConnector,
  clock: Clock
)(using system: ActorSystem, ec: ExecutionContext)
  extends Job
  with LockService
  with Logging
  with Transactions {

  given TransactionConfiguration = TransactionConfiguration.strict

  val lockId: String = "import-offices"
  val ttl: Duration  = 1.hour

  private[schedulers] def processCustomsOffices(
    session: ClientSession,
    customsOffices: List[CustomsOffice],
    domainPhase: DomainPhase
  ): Future[List[CustomsOfficeListsInstruction]] = {
    logger.info("Importing customs office lists")
      customsOfficeListsRepository
        .fetchCustomsOfficeReferenceNumbers(session, domainPhase)
        .flatMap { existingReferenceNumbers =>
          val incomingCustomsOffices   = customsOffices.groupBy(_.referenceNumber)
          val incomingReferenceNumbers = incomingCustomsOffices.keySet
          val mergedReferenceNumbers   = existingReferenceNumbers.union(incomingReferenceNumbers)

          val instructions = List.newBuilder[CustomsOfficeListsInstruction]

          for (referenceNumber <- mergedReferenceNumbers) {

            val hasExistingOffice = existingReferenceNumbers.contains(referenceNumber)
            val maybeNewOffice = incomingCustomsOffices.get(referenceNumber).flatMap(_.headOption)

            (hasExistingOffice, maybeNewOffice) match {
              // First case is when there may or may not be an existing office with the reference number and new office details are available, we would Upsert.
              case (_, Some(newOffice)) =>
                instructions += UpsertCustomsOffice(
                  newOffice.copy(domain = Some(domainPhase.domain), phase = Some(domainPhase.phase))
                )
              // Second case is when we have an existing office and don't have new office details, we would need to mark this reference number as missing and expire it.
              case (true, None) =>
                val startOfToday = LocalDate.now(clock).atStartOfDay(ZoneOffset.UTC)
                instructions += RecordMissingCustomsOffice(
                  domainPhase,
                  referenceNumber,
                  startOfToday.toInstant
                )
              case (false, None) =>
                throw IllegalStateException(
                  "Impossible case - we have neither a new nor existing entry for a key"
                )
            }
          }
          Future.successful(instructions.result())
        }
  }

  private[schedulers] def importCustomsOfficeLists(customsOfficeListsConfig: CustomsOfficeListJob): Future[Unit] = {
    val domainPhase = customsOfficeListsConfig.domainPhase
    val job = for {
      preIngestOfficeCount <- customsOfficeListsRepository.customsOfficesCount(
        clock.instant(),
        domain = Some(domainPhase.domain),
        phase = Some(domainPhase.phase)
      )
      _ = logger.info(
        s"Number of ${domainPhase.domain} ${domainPhase.phase} Customs Offices pre-ingest: $preIngestOfficeCount"
      )

      customOfficeLists <- dpsConnector
        .fetchCustomsOfficeLists(domainPhase)
        .delay(1.second, DelayOverflowStrategy.backpressure)
        .mapConcat(_.elements)
        .map(customsOfficeList =>
          CustomsOffice.fromDpsCustomOfficeList(customsOfficeList, domainPhase)
        )
        .withAttributes(ActorAttributes.withSupervisionStrategy { err =>
          logger.error(
            s"Stopping customs office list import job due to exception",
            err
          )
          Supervision.stop
        })
        .runWith(Sink.seq)
      _ <- withSessionAndTransaction { session =>
        for {
          instructions <- processCustomsOffices(session, customOfficeLists.toList, domainPhase)
          _            <- customsOfficeListsRepository.executeInstructions(session, instructions)
        } yield ()

      }
    } yield ()
    job.map { _ =>
      logger.info("Import customs offices job completed successfully")
    }
  }

  def execute(
    context: JobExecutionContext
  ): Unit =
    Await.result(
      withLock(importCustomsOfficeLists(jobConfig)).map {
        _.getOrElse { logger.info("Import Customs offices job lock could not be obtained") }
      },
      Duration.Inf
    )
}

object ImportCustomsOfficesListJob {
  @Singleton
  class Factory @Inject() (
    mongoComponent: MongoComponent,
    lockRepository: MongoLockRepository,
    customsOfficeListsRepository: CustomsOfficeListsRepository,
    dpsConnector: DpsConnector,
    clock: Clock
  )(using system: ActorSystem, ec: ExecutionContext) {
    def apply(jobConfig: JobConfig.CustomsOfficeListJob) = new ImportCustomsOfficesListJob(
      jobConfig,
      mongoComponent,
      lockRepository,
      customsOfficeListsRepository,
      dpsConnector,
      clock
    )
  }
}

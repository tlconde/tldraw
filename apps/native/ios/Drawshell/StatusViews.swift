import UIKit

/// Full-screen native error view with a Retry button (SPEC.md section 8).
final class ErrorOverlayView: UIView {
    var onRetry: (() -> Void)?

    private let titleLabel = UILabel()
    private let messageLabel = UILabel()
    private let retryButton = UIButton(configuration: .filled())

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .systemBackground
        isHidden = true

        titleLabel.font = .preferredFont(forTextStyle: .title2)
        titleLabel.adjustsFontForContentSizeCategory = true
        titleLabel.textAlignment = .center
        titleLabel.numberOfLines = 0
        titleLabel.accessibilityTraits = .header

        messageLabel.font = .preferredFont(forTextStyle: .body)
        messageLabel.adjustsFontForContentSizeCategory = true
        messageLabel.textColor = .secondaryLabel
        messageLabel.textAlignment = .center
        messageLabel.numberOfLines = 0

        retryButton.configuration?.title = "Retry"
        retryButton.addAction(UIAction { [weak self] _ in self?.onRetry?() }, for: .primaryActionTriggered)

        let stack = UIStackView(arrangedSubviews: [titleLabel, messageLabel, retryButton])
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 16
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        NSLayoutConstraint.activate([
            stack.centerYAnchor.constraint(equalTo: safeAreaLayoutGuide.centerYAnchor),
            stack.leadingAnchor.constraint(equalTo: readableContentGuide.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: readableContentGuide.trailingAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    func show(title: String, message: String) {
        titleLabel.text = title
        messageLabel.text = message
        isHidden = false
        UIAccessibility.post(notification: .screenChanged, argument: titleLabel)
    }

    func hide() {
        isHidden = true
    }
}

/// A one-line notice near the bottom of the screen that fades out by itself. Tap to dismiss.
final class NoticeBanner: UIView {
    static let visibleFor: Duration = .seconds(8)

    private let label = UILabel()
    private var generation = 0

    override init(frame: CGRect) {
        super.init(frame: frame)
        isHidden = true
        alpha = 0
        backgroundColor = .secondarySystemBackground
        layer.cornerRadius = 12
        layer.cornerCurve = .continuous
        layer.borderWidth = 1
        layer.borderColor = UIColor.separator.cgColor

        label.font = .preferredFont(forTextStyle: .subheadline)
        label.adjustsFontForContentSizeCategory = true
        label.numberOfLines = 0
        label.textAlignment = .center
        label.translatesAutoresizingMaskIntoConstraints = false
        addSubview(label)
        NSLayoutConstraint.activate([
            label.topAnchor.constraint(equalTo: topAnchor, constant: 10),
            label.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -10),
            label.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            label.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
        ])
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(dismissNow)))
        isAccessibilityElement = true
        accessibilityTraits = .staticText

        // CGColor does not follow dark mode by itself.
        registerForTraitChanges([UITraitUserInterfaceStyle.self]) { (banner: NoticeBanner, _) in
            banner.layer.borderColor = UIColor.separator.resolvedColor(with: banner.traitCollection).cgColor
        }
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    func show(_ text: String) {
        generation += 1
        let shown = generation
        label.text = text
        accessibilityLabel = text
        superview?.bringSubviewToFront(self)
        isHidden = false
        UIView.animate(withDuration: 0.2) { self.alpha = 1 }
        UIAccessibility.post(notification: .announcement, argument: text)

        Task { @MainActor [weak self] in
            try? await Task.sleep(for: Self.visibleFor)
            guard let self, self.generation == shown else { return }
            self.dismissNow()
        }
    }

    @objc private func dismissNow() {
        UIView.animate(withDuration: 0.2, animations: { self.alpha = 0 }) { _ in
            if self.alpha == 0 { self.isHidden = true }
        }
    }
}
